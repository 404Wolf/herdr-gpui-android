package dev.herdr.android;

import static dev.herdr.android.LinkMachine.Source.DEFAULT;
import static dev.herdr.android.LinkMachine.Source.PHYSICAL;
import static dev.herdr.android.LinkRig.ATTACH_MS;
import static dev.herdr.android.LinkRig.CELL;
import static dev.herdr.android.LinkRig.LIST_MS;
import static dev.herdr.android.LinkRig.OLD;
import static dev.herdr.android.LinkRig.PROBE_RTT_MS;
import static dev.herdr.android.LinkRig.VPN;
import static dev.herdr.android.LinkRig.WIFI;
import static dev.herdr.android.LinkRig.nets;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import dev.herdr.android.LinkMachine.Effect;
import dev.herdr.android.LinkMachine.EffectKind;
import dev.herdr.android.LinkMachine.Event;
import dev.herdr.android.LinkMachine.NetShape;
import dev.herdr.android.LinkMachine.Phase;
import dev.herdr.android.LinkMachine.Timer;
import dev.herdr.android.LinkMachine.Trigger;
import dev.herdr.android.LinkRig.Host;

import org.junit.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * Reconnects as Wolf meets them, on a fake clock, against the design's targets: Wi-Fi on and
 * off, handovers, airplane mode, the app in the background, and the train (tunnels, dead spots,
 * tower handoffs, a flapping signal). The host takes {@link LinkRig#LIST_MS} to list and
 * {@link LinkRig#ATTACH_MS} to attach; a live session answers a probe in
 * {@link LinkRig#PROBE_RTT_MS}; a dial into a dead path is never answered.
 */
public class ReconnectScenarioTest {
    private static final NetShape VPN_UP = new NetShape(true, 1 << 4, "100.101.102.103/32");
    private static final NetShape VPN_DOWN = new NetShape(false, 1 << 4, "100.101.102.103/32");
    private static final NetShape CELL_TOWER_A = new NetShape(true, 1, "10.20.30.40/30");
    private static final NetShape CELL_TOWER_B = new NetShape(true, 1, "10.20.99.41/30");

    /** Target: Wi-Fi off to "No network" within 600 ms; Wi-Fi on to live within 1.5 s. */
    @Test
    public void wifiOffWithNoCellularSaysNoNetworkWithinTheGraceThenIsLiveSoonAfterItReturns() {
        LinkRig rig = LinkRig.liveOnWifi();
        rig.host = Host.REACHABLE;
        rig.oldAlive = false;
        rig.on(Event.lost(PHYSICAL, WIFI));
        assertFalse("nothing is sent over it at once", rig.machine.inputAllowed(OLD));
        rig.advance(LinkMachine.GRACE_MS);
        assertEquals(Phase.NO_NETWORK, rig.machine.phase());
        assertTrue("No network shows at 500 ms", rig.machine.status().down() && rig.machine.status().offline());
        assertTrue(rig.effects.contains(Effect.dropLive(OLD)));

        rig.advance(10_000);
        assertEquals("no dial without a network", 0, rig.dialedAt.size());

        long back = rig.clock.now();
        rig.on(Event.available(PHYSICAL, WIFI));
        assertEquals("dialled the moment Wi-Fi returned", Long.valueOf(back), rig.dialedAt.get(0));
        assertTrue(rig.untilLive(1_500) <= 1_500);
        assertEquals(Trigger.NO_NETWORK, rig.machine.lastTrigger());
    }

    /** Target: a handover the old link survives reconnects nothing; input back within one round trip. */
    @Test
    public void aHandoverTheOldLinkSurvivesKeepsItAndCancelsTheSpare() {
        LinkRig rig = LinkRig.liveOnWifiAndCell();
        long change = rig.clock.now();
        rig.on(Event.lost(PHYSICAL, WIFI));
        assertEquals(Phase.RACING, rig.machine.phase());
        assertEquals(PROBE_RTT_MS, rig.untilLive(1_000));
        assertTrue(rig.machine.inputAllowed(OLD));
        assertTrue(rig.effects.contains(Effect.cancel(1)));
        assertFalse("never torn down", rig.effects.contains(Effect.dropLive(OLD)));
        assertFalse(rig.machine.status().down());
        assertEquals(1, rig.dialsSince(change));
    }

    /** Target: a handover that kills the old link is live within 1 s of the spare's list. */
    @Test
    public void aHandoverThatKillsTheOldLinkLandsTheSpareWithinASecondOfItsList() {
        LinkRig rig = LinkRig.liveOnWifiAndCell();
        rig.host = Host.REACHABLE;
        rig.oldAlive = false;
        long change = rig.clock.now();
        rig.on(Event.lost(PHYSICAL, WIFI));
        long took = rig.untilLive(2_000);
        assertTrue(rig.effects.contains(Effect.dropLive(OLD)));
        assertTrue("live " + took + " ms after the handover", took <= LIST_MS + 1_000);
        assertEquals(LinkRig.handleOf(1), rig.machine.owner());
        assertEquals(1, rig.dialsSince(change));
        assertEquals(Trigger.NETWORK, rig.machine.lastTrigger());
    }

    @Test
    public void airplaneModeOffThenOnIsLiveSoonAfterItsNetworksReturnAndNeverLandsACancelledAttempt() {
        LinkRig rig = LinkRig.liveOnWifiAndCell();
        rig.oldAlive = false;
        rig.on(Event.available(DEFAULT, VPN));
        rig.on(Event.shape(DEFAULT, VPN, VPN_UP));
        rig.on(Event.lost(PHYSICAL, WIFI));
        rig.on(Event.lost(PHYSICAL, CELL));
        rig.on(Event.lost(DEFAULT, VPN));
        rig.advance(LinkMachine.GRACE_MS);
        assertEquals(Phase.NO_NETWORK, rig.machine.phase());
        long none = rig.clock.now();
        rig.advance(5_000);
        assertEquals("no dial without a network", 0, rig.dialsSince(none));

        rig.host = Host.REACHABLE;
        long back = rig.clock.now();
        // The burst: Wi-Fi, cellular, then the VPN validates again, within 60 ms.
        rig.on(Event.available(PHYSICAL, WIFI));
        rig.advance(30);
        rig.on(Event.available(PHYSICAL, CELL));
        rig.advance(30);
        rig.on(Event.available(DEFAULT, VPN));
        rig.on(Event.shape(DEFAULT, VPN, VPN_DOWN));
        rig.untilLive(1_500);
        assertTrue(rig.clock.now() - back <= 1_500);
        assertEquals(Long.valueOf(back), rig.dialedAt.get(rig.dialedAt.size() - rig.dialsSince(back)));
        assertTrue("at most two in flight: " + rig.mostInFlight, rig.mostInFlight <= LinkMachine.MAX_RACERS);
        assertCancelledNeverLanded(rig);
    }

    /** Target: back within the minute, live within 200 ms, with no new session. */
    @Test
    public void backTenSecondsAfterLeavingProbesTheParkedSessionAndKeepsIt() {
        LinkRig rig = LinkRig.liveOnWifi();
        rig.on(Event.background());
        assertEquals(Phase.PARKED, rig.machine.phase());
        rig.advance(10_000);
        rig.on(Event.foreground(0, nets(WIFI)));
        assertTrue(rig.effects.contains(Effect.unpark(OLD)));
        assertFalse("input waits for its proof", rig.machine.inputAllowed(OLD));
        assertTrue(rig.untilLive(200) <= 200);
        assertEquals("no new session", 0, rig.dialedAt.size());
    }

    @Test
    public void aParkedSessionThatDiedGetsASpareAfterASecond() {
        LinkRig rig = LinkRig.liveOnWifi();
        rig.host = Host.REACHABLE;
        rig.on(Event.background());
        rig.advance(30_000);
        rig.oldAlive = false;
        rig.on(Event.foreground(0, nets(WIFI)));
        assertEquals(Phase.RACING, rig.machine.phase());
        long took = rig.untilLive(3_000);
        assertEquals(LinkMachine.SPARE_MS + LIST_MS + ATTACH_MS, took);
        assertTrue(rig.effects.contains(Effect.dropLive(OLD)));
    }

    /** Target: back after the minute, live within 1.2 s. Expiry counts deep sleep (the machine's clock). */
    @Test
    public void ninetySecondsAwayClosesTheParkedSessionAndComingBackIsLiveWithinASecond() {
        LinkRig rig = LinkRig.liveOnWifi();
        rig.host = Host.REACHABLE;
        rig.on(Event.background());
        rig.advance(90_000);
        assertEquals(Phase.OFF_SCREEN, rig.machine.phase());
        assertTrue(rig.effects.contains(Effect.closeParked(OLD)));
        rig.on(Event.foreground(0, nets(WIFI)));
        assertEquals(1, rig.dialedAt.size());
        assertTrue(rig.untilLive(1_200) <= 1_200);
    }

    @Test
    public void herdrRestartingEndsTheLinkAndDialsAtOnce() {
        LinkRig rig = LinkRig.liveOnWifi();
        long lost = rig.clock.now();
        rig.on(Event.liveLost(OLD));
        assertEquals(Phase.DIALING, rig.machine.phase());
        assertEquals(Long.valueOf(lost), rig.dialedAt.get(0));
    }

    /**
     * T1: a tunnel. No network event, the link just goes silent for 30 s. Target: in doubt two
     * missed pings after the last byte (2 s), the mark 0.7 s later, dead 2 s after the doubt;
     * back, live within the ladder's step and a second.
     */
    @Test
    public void aTunnelIsDeclaredDeadFourSecondsAfterItsLastByteAndTheLinkSnapsBackWhenTheSignalDoes() {
        LinkRig rig = LinkRig.liveOnWifiAndCell();
        rig.host = Host.BLACKHOLE;
        rig.oldAlive = false;
        long lastByte = rig.lastHeard;
        long doubt = until(rig, () -> rig.machine.phase() == Phase.RACING, 5_000);
        assertTrue("in doubt " + (doubt - lastByte) + " ms after the last byte",
                doubt - lastByte >= LinkMachine.SILENT_MS && doubt - lastByte <= LinkMachine.SILENT_MS + LinkRig.POLL_MS);
        assertEquals(Trigger.SILENCE, rig.machine.trigger());
        assertEquals("a spare dials at once", 1, rig.dialsSince(doubt));
        assertFalse(rig.machine.status().down());
        rig.advance(LinkMachine.MARK_MS);
        assertTrue("the mark shows", rig.machine.status().down());

        rig.advance(doubt + LinkMachine.SILENCE_DEADLINE_MS - 1 - rig.clock.now());
        assertEquals("still in doubt just before its deadline", Phase.RACING, rig.machine.phase());
        rig.advance(1);
        assertTrue("dead at the deadline", rig.effects.contains(Effect.dropLive(OLD)));

        rig.advance(lastByte + 30_000 - rig.clock.now());
        assertTrue(rig.machine.status().reconnecting());
        for (int i = 1; i < rig.dialedAt.size(); i++) {
            long gap = rig.dialedAt.get(i) - rig.dialedAt.get(i - 1);
            assertTrue("dials kept going: " + rig.dialedAt, gap <= 4_800);
        }
        assertTrue("never more than two in flight", rig.mostInFlight <= LinkMachine.MAX_RACERS);

        rig.host = Host.REACHABLE;
        long took = rig.untilLive(6_000);
        assertTrue("live " + took + " ms after the signal", took <= 4_800 + 1_000);
        assertEquals(Trigger.SILENCE, rig.machine.lastTrigger());
    }

    /** A link busy with a slow call still pings beside it: it never goes in doubt while it answers. */
    @Test
    public void aLiveLinkThatAnswersItsPingsIsNeverInDoubt() {
        LinkRig rig = LinkRig.liveOnWifiAndCell();
        rig.advance(60_000);
        assertEquals(Phase.LIVE, rig.machine.phase());
        assertEquals(0, rig.dialedAt.size());
    }

    /** T2: a three-minute tunnel never stops the dials, and slows them to one each 10 s. */
    @Test
    public void aThreeMinuteTunnelNeverGivesUpAndSlowsToOneDialEveryTenSeconds() {
        LinkRig rig = LinkRig.liveOnWifiAndCell();
        rig.host = Host.BLACKHOLE;
        long start = rig.clock.now();
        rig.on(Event.liveLost(OLD));
        rig.advance(180_000);
        assertTrue(rig.machine.status().reconnecting());
        assertTrue("still dialling at the end", rig.dialsSince(start + 165_000) >= 1);
        long previous = -1;
        for (long at : rig.dialedAt) {
            if (at >= start + LinkLadder.SLOW_AFTER_MS + 20_000 && previous >= 0) {
                long gap = at - previous;
                assertTrue("slow steps: " + rig.dialedAt, gap >= LinkLadder.SLOW_MS * 0.8 && gap <= LinkLadder.SLOW_MS * 1.2);
            }
            previous = at;
        }
        assertTrue("bounded radio use: " + rig.dialedAt.size(), rig.dialedAt.size() < 70);
        rig.host = Host.REACHABLE;
        assertTrue(rig.untilLive(LinkLadder.SLOW_MS + 1_000) <= LinkLadder.SLOW_MS * 1.2 + 1_000);
    }

    /** T3: a cell tower handoff gives the network a new address and no other event. */
    @Test
    public void aTowerHandoffWithANewAddressRacesAtOnce() {
        LinkRig rig = LinkRig.liveOn(CELL);
        rig.on(Event.shape(PHYSICAL, CELL, CELL_TOWER_A));
        rig.host = Host.REACHABLE;
        rig.oldAlive = false;
        long handoff = rig.clock.now();
        rig.on(Event.shape(PHYSICAL, CELL, CELL_TOWER_B));
        assertEquals(Phase.RACING, rig.machine.phase());
        assertEquals(Long.valueOf(handoff), rig.dialedAt.get(0));
        assertEquals(LIST_MS + ATTACH_MS, rig.untilLive(2_000));
        assertTrue(rig.effects.contains(Effect.dropLive(OLD)));
    }

    /** T4: Wi-Fi and 5G flapping, six events in three seconds. */
    @Test
    public void aFlappingSignalNeverHasMoreThanTwoDialsAndNeverLandsACancelledOne() {
        LinkRig rig = LinkRig.liveOnWifiAndCell();
        rig.oldAlive = false;
        rig.on(Event.available(DEFAULT, VPN));
        rig.on(Event.shape(DEFAULT, VPN, VPN_UP));
        rig.host = Host.BLACKHOLE;
        rig.on(Event.lost(PHYSICAL, WIFI));
        rig.advance(500);
        rig.on(Event.available(PHYSICAL, WIFI));
        rig.advance(500);
        rig.on(Event.lost(PHYSICAL, WIFI));
        rig.advance(500);
        rig.on(Event.available(PHYSICAL, WIFI));
        rig.advance(500);
        rig.on(Event.shape(DEFAULT, VPN, VPN_DOWN));
        rig.advance(500);
        int dials = rig.dialedAt.size();
        rig.on(Event.shape(DEFAULT, VPN, VPN_UP));
        assertEquals("each event dials at once", dials + 1, rig.dialedAt.size());
        assertTrue("at most two in flight: " + rig.mostInFlight, rig.mostInFlight <= LinkMachine.MAX_RACERS);
        // Both slots hold dials lost in the dead path: the next waits for the older one's deadline.
        rig.host = Host.REACHABLE;
        assertTrue(rig.untilLive(3_000) <= LinkMachine.DIAL_DEADLINE_MS + LIST_MS + ATTACH_MS);
        assertCancelledNeverLanded(rig);
    }

    /** T5: five minutes with no network cost nothing; its return dials at once. */
    @Test
    public void fiveMinutesWithoutANetworkMakeNoDialsAndItsReturnDialsAtOnce() {
        LinkRig rig = LinkRig.liveOnWifi();
        rig.oldAlive = false;
        rig.on(Event.lost(PHYSICAL, WIFI));
        rig.advance(5 * 60_000);
        assertEquals(0, rig.dialedAt.size());
        assertEquals(Phase.NO_NETWORK, rig.machine.phase());
        long back = rig.clock.now();
        rig.on(Event.available(PHYSICAL, CELL));
        assertEquals(Long.valueOf(back), rig.dialedAt.get(0));
    }

    /**
     * T6: a dead spot with no network event: the old stream goes silent for good and the signal
     * returns, with no event either, at any moment of the first ten seconds. Detection is part
     * of it (two missed pings put the link in doubt and a spare dials), as is the ladder's next
     * dial finding the signal back. Swept over where the outage falls between two pings.
     * Target: a signal back 1 s or more after the outage began is live within 2 s of its
     * return; one back sooner, within 3 s of the outage.
     */
    @Test
    public void theSignalReturningAnyTimeEarlyInASilentDeadSpotIsLiveWithinTwoSeconds() {
        for (long offset = 0; offset < LinkRig.PING_MS; offset += 250) {
            for (long returns = 0; returns < 10_000; returns += 50) {
                LinkRig rig = LinkRig.liveOnWifiAndCell();
                rig.advance(offset);
                rig.host = Host.BLACKHOLE;
                rig.oldAlive = false;
                long outage = rig.clock.now();
                rig.advance(returns);
                rig.host = Host.REACHABLE;
                long live = until(rig, () -> rig.machine.phase() == Phase.LIVE && rig.machine.owner() != OLD, 4_000);
                String when = "back at " + returns + " ms (offset " + offset + "): live at " + (live - outage) + " ms";
                if (returns >= 1_000) assertTrue(when, live - outage - returns <= 2_000);
                else assertTrue(when, live - outage <= 3_000);
                assertTrue(when, rig.mostInFlight <= LinkMachine.MAX_RACERS);
            }
        }
    }

    /** T7: blips shorter than the mark's wait never show it; input waits meanwhile. */
    @Test
    public void aBlipUnderSevenHundredMillisecondsNeverShowsTheMark() {
        LinkRig rig = LinkRig.liveOnWifiAndCell();
        rig.oldAlive = false;
        rig.on(Event.lost(PHYSICAL, WIFI));
        rig.advance(300);
        rig.on(Event.available(PHYSICAL, WIFI));
        for (int i = 0; i < 30; i++) {
            assertFalse("input is held back meanwhile", rig.machine.inputAllowed(OLD));
            rig.advance(10);
            assertFalse(rig.machine.status().down());
        }
        // The old link answers over the path that came back.
        rig.oldAlive = true;
        rig.on(Event.available(PHYSICAL, 103L));
        rig.untilLive(LinkMachine.MARK_MS);
        for (int i = 0; i < 100; i++) {
            assertFalse(rig.machine.status().down());
            assertTrue(rig.machine.inputAllowed(OLD));
            rig.advance(10);
        }
    }

    /** T8: bandwidth and signal updates arrive as the same shape; they never reset the ladder or dial. */
    @Test
    public void noisyCapabilityUpdatesNeitherDialNorRestartTheLadder() {
        LinkRig quiet = deadSpot();
        LinkRig noisy = deadSpot();
        quiet.advance(5_000);
        for (int i = 0; i < 50; i++) {
            noisy.on(Event.shape(PHYSICAL, WIFI, CELL_TOWER_A));
            noisy.advance(100);
        }
        quiet.advance(30_000);
        noisy.advance(30_000);
        assertEquals("the same dials, at the same times", quiet.dialedAt, noisy.dialedAt);
        // A real change (a new address) dials at once, and starts the ladder again: its next
        // step is the first one, not the slow one the dead spot had reached.
        int dials = noisy.dialedAt.size();
        List<Effect> change = noisy.on(Event.shape(PHYSICAL, WIFI, CELL_TOWER_B));
        assertEquals(dials + 1, noisy.dialedAt.size());
        assertTrue(change.toString(), change.contains(Effect.arm(Timer.RETRY, LinkLadder.STEPS_MS[0])));
    }

    /** Moves time on in 10 ms steps until {@code done}; returns when, failing past {@code mostMs}. */
    private static long until(LinkRig rig, BooleanSupplier done, long mostMs) {
        long start = rig.clock.now();
        while (!done.getAsBoolean()) {
            if (rig.clock.now() - start > mostMs) throw new AssertionError("not within " + mostMs + " ms: " + rig.machine.phase());
            rig.advance(10);
        }
        return rig.clock.now();
    }

    private static LinkRig deadSpot() {
        LinkRig rig = LinkRig.liveOnWifiAndCell();
        rig.on(Event.shape(PHYSICAL, WIFI, CELL_TOWER_A));
        rig.host = Host.BLACKHOLE;
        rig.on(Event.liveLost(OLD));
        return rig;
    }

    private static void assertCancelledNeverLanded(LinkRig rig) {
        Set<Integer> cancelled = new HashSet<>();
        for (Effect effect : rig.effects) {
            if (effect.kind == EffectKind.CANCEL) cancelled.add(effect.attempt);
            if (effect.kind == EffectKind.LAND) {
                assertFalse("#" + effect.attempt + " landed after it was cancelled",
                        cancelled.contains(effect.attempt));
            }
        }
    }
}
