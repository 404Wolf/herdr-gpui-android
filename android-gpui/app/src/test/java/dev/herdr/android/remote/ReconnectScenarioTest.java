package dev.herdr.android;

import static dev.herdr.android.LinkMachine.Source.DEFAULT;
import static dev.herdr.android.LinkMachine.Source.PHYSICAL;
import static dev.herdr.android.LinkRig.CELL;
import static dev.herdr.android.LinkRig.VPN;
import static dev.herdr.android.LinkRig.WIFI;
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
import java.util.Set;

/**
 * Reconnects as Wolf meets them, on a fake clock: Wi-Fi on and off, handovers, airplane mode,
 * the app in the background, and the train (tunnels, dead spots, tower handoffs, a flapping
 * signal), each with the time the link takes to come back or to say it is down.
 */
public class ReconnectScenarioTest {
    private static final NetShape VPN_UP = new NetShape(true, 1 << 4, "100.101.102.103/32");
    private static final NetShape VPN_DOWN = new NetShape(false, 1 << 4, "100.101.102.103/32");
    private static final NetShape CELL_TOWER_A = new NetShape(true, 1, "10.20.30.40/30");
    private static final NetShape CELL_TOWER_B = new NetShape(true, 1, "10.20.99.41/30");

    /** Moves time on in poll-sized steps until the link is live; returns how long it took. */
    private static long untilLive(LinkRig rig, long mostMs) {
        long start = rig.clock.now();
        while (rig.machine.phase() != Phase.LIVE) {
            assertTrue("not live within " + mostMs + " ms: " + rig.machine.phase(),
                    rig.clock.now() - start <= mostMs);
            rig.advance(50);
        }
        return rig.clock.now() - start;
    }

    @Test
    public void wifiOffWithNoCellularSaysNoNetworkWithinTheGraceThenDialsTheMomentItReturns() {
        LinkRig rig = LinkRig.liveOnWifi();
        rig.host = Host.REACHABLE;
        rig.on(Event.lost(PHYSICAL, WIFI));
        assertTrue("nothing is sent over it at once", rig.machine.inDoubt());
        rig.advance(LinkMachine.GRACE_MS);
        assertEquals(Phase.NO_NETWORK, rig.machine.phase());
        assertTrue("the mark shows within 600 ms", rig.machine.down() && rig.machine.offline());
        assertTrue(rig.effects.contains(Effect.dropLive()));

        rig.advance(10_000);
        assertEquals("no dial without a network", 0, rig.dialedAt.size());

        long back = rig.clock.now();
        rig.on(Event.available(PHYSICAL, WIFI));
        assertEquals("dialled the moment Wi-Fi returned", Long.valueOf(back), rig.dialedAt.get(0));
        untilLive(rig, LinkRig.LIST_MS + LinkRig.ATTACH_MS);
        assertEquals(Trigger.NO_NETWORK, rig.machine.lastTrigger());
    }

    @Test
    public void aHandoverTheOldLinkSurvivesKeepsItAndCancelsTheSpare() {
        LinkRig rig = LinkRig.liveOnWifiAndCell();
        long change = rig.clock.now();
        rig.on(Event.lost(PHYSICAL, WIFI));
        assertEquals(Phase.RACING, rig.machine.phase());
        rig.advance(300);
        // The core's refresh answered over the roamed path 100 ms ago.
        rig.on(Event.heard(100, false));
        assertEquals(Phase.LIVE, rig.machine.phase());
        assertTrue(rig.effects.contains(Effect.cancel(1)));
        assertFalse("never torn down", rig.effects.contains(Effect.dropLive()));
        assertFalse(rig.machine.down());
        assertEquals(1, rig.dialsSince(change));
    }

    @Test
    public void aHandoverThatKillsTheOldLinkLandsTheSpareWithoutShowingTheMark() {
        LinkRig rig = LinkRig.liveOnWifiAndCell();
        rig.host = Host.REACHABLE;
        rig.on(Event.lost(PHYSICAL, WIFI));
        rig.advance(200);
        rig.on(Event.heard(2_200, false));
        boolean markShown = false;
        long took = 0;
        while (rig.machine.phase() != Phase.LIVE) {
            markShown |= rig.machine.down();
            rig.advance(50);
            took += 50;
        }
        assertTrue(rig.effects.contains(Effect.dropLive()));
        assertTrue("live " + took + " ms after the handover", took + 200 <= 1_000);
        assertFalse("a quick handover never shows the mark", markShown);
        assertEquals(Trigger.NETWORK, rig.machine.lastTrigger());
    }

    @Test
    public void airplaneModeOffThenOnDialsOnceItsNetworksReturnAndNeverLandsACancelledAttempt() {
        LinkRig rig = LinkRig.liveOnWifiAndCell();
        rig.on(Event.available(DEFAULT, VPN));
        rig.on(Event.shape(DEFAULT, VPN, VPN_UP));
        rig.on(Event.lost(PHYSICAL, WIFI));
        rig.on(Event.lost(PHYSICAL, CELL));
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
        rig.on(Event.shape(DEFAULT, VPN, VPN_DOWN));
        untilLive(rig, 1_000);
        assertEquals(Long.valueOf(back), rig.dialedAt.get(rig.dialedAt.size() - rig.dialsSince(back)));
        assertTrue("at most two in flight: " + rig.mostInFlight, rig.mostInFlight <= LinkMachine.MAX_RACERS);
        assertCancelledNeverLanded(rig);
    }

    @Test
    public void backTenSecondsAfterLeavingReusesTheParkedSession() {
        LinkRig rig = LinkRig.liveOnWifi();
        rig.on(Event.background());
        assertEquals(Phase.PARKED, rig.machine.phase());
        rig.advance(10_000);
        rig.on(Event.foreground(true));
        assertTrue(rig.effects.contains(Effect.unpark()));
        // Its first poll: the session kept refreshing while parked.
        rig.on(Event.heard(800, false));
        assertEquals(Phase.LIVE, rig.machine.phase());
        assertEquals("no new session", 0, rig.dialedAt.size());
    }

    @Test
    public void aParkedSessionThatWentQuietGetsASpareAfterASecond() {
        LinkRig rig = LinkRig.liveOnWifi();
        rig.on(Event.background());
        rig.advance(30_000);
        rig.on(Event.foreground(true));
        // Frozen in the background: nothing heard for 30 s.
        rig.on(Event.heard(30_000, false));
        assertEquals(Phase.RACING, rig.machine.phase());
        rig.advance(LinkMachine.SPARE_MS);
        assertEquals(1, rig.dialedAt.size());
        rig.advance(200);
        // Unfrozen, its refresh answers: the spare goes.
        rig.on(Event.heard(50, false));
        assertEquals(Phase.LIVE, rig.machine.phase());
        assertTrue(rig.effects.contains(Effect.cancel(1)));
    }

    @Test
    public void ninetySecondsAwayClosesTheParkedSessionAndComingBackDials() {
        LinkRig rig = LinkRig.liveOnWifi();
        rig.host = Host.REACHABLE;
        rig.on(Event.background());
        rig.advance(90_000);
        assertEquals(Phase.OFF_SCREEN, rig.machine.phase());
        assertTrue(rig.effects.contains(Effect.closeParked()));
        rig.on(Event.foreground(false));
        assertEquals(1, rig.dialedAt.size());
        untilLive(rig, 1_000);
    }

    @Test
    public void herdrRestartingEndsTheLinkAndDialsAtOnce() {
        LinkRig rig = LinkRig.liveOnWifi();
        long lost = rig.clock.now();
        rig.on(Event.liveLost());
        assertEquals(Phase.DIALING, rig.machine.phase());
        assertEquals(Long.valueOf(lost), rig.dialedAt.get(0));
    }

    /** T1: a tunnel. No network event, the link just goes silent for 30 s. */
    @Test
    public void aTunnelIsDeclaredDeadAtSixSecondsAndTheLinkSnapsBackWhenTheSignalDoes() {
        LinkRig rig = LinkRig.liveOnWifiAndCell();
        rig.host = Host.BLACKHOLE;
        long lastByte = rig.clock.now();
        rig.advance(LinkMachine.SILENT_MS);
        rig.on(Event.heard(LinkMachine.SILENT_MS, false));
        assertEquals("two missed refreshes: in doubt", Phase.RACING, rig.machine.phase());
        assertEquals("a spare dials at once", 1, rig.dialsSince(lastByte));
        assertFalse(rig.machine.down());
        rig.advance(LinkMachine.MARK_MS);
        assertTrue("the mark shows at 4.7 s", rig.machine.down());

        rig.advance(lastByte + 6_000 - 1 - rig.clock.now());
        assertTrue("still in doubt just before 6 s", rig.machine.inDoubt());
        rig.advance(1);
        assertFalse("dead at 6 s", rig.machine.inDoubt());
        assertTrue(rig.effects.contains(Effect.dropLive()));

        rig.advance(lastByte + 30_000 - rig.clock.now());
        assertTrue(rig.machine.reconnecting());
        // Never more than the ladder's 4 s step (and its jitter) after a dial gave up.
        for (int i = 1; i < rig.dialedAt.size(); i++) {
            long gap = rig.dialedAt.get(i) - rig.dialedAt.get(i - 1);
            assertTrue("dials kept going: " + rig.dialedAt, gap <= LinkRig.ATTEMPT_MS + 4_800);
        }
        assertTrue(rig.dialsSince(lastByte + 24_000) >= 1);

        rig.host = Host.REACHABLE;
        long took = untilLive(rig, 8_000);
        // At most the dial still in its dead path, the ladder's 4 s step, then a list and an attach.
        assertTrue("live " + took + " ms after the signal", took <= LinkRig.ATTEMPT_MS + 4_000 + 500);
        assertEquals(Trigger.SILENCE, rig.machine.lastTrigger());
    }

    /** T2: a three-minute tunnel never stops the dials, and slows them to one each 10 s. */
    @Test
    public void aThreeMinuteTunnelNeverGivesUpAndSlowsToOneDialEveryTenSeconds() {
        LinkRig rig = LinkRig.liveOnWifiAndCell();
        rig.host = Host.BLACKHOLE;
        long start = rig.clock.now();
        rig.on(Event.liveLost());
        rig.advance(180_000);
        assertTrue(rig.machine.reconnecting());
        assertTrue("still dialling at the end", rig.dialsSince(start + 165_000) >= 1);
        long previous = -1;
        for (long at : rig.dialedAt) {
            if (at >= start + LinkLadder.SLOW_AFTER_MS + 20_000 && previous >= 0) {
                assertTrue("slow steps: " + rig.dialedAt, at - previous >= LinkLadder.SLOW_MS);
            }
            previous = at;
        }
        assertTrue("bounded radio use: " + rig.dialedAt.size(), rig.dialedAt.size() < 60);
        rig.host = Host.REACHABLE;
        untilLive(rig, LinkLadder.SLOW_MS + LinkRig.ATTEMPT_MS + 1_000);
    }

    /** T3: a cell tower handoff gives the network a new address and no other event. */
    @Test
    public void aTowerHandoffWithANewAddressRacesAtOnce() {
        LinkRig rig = new LinkRig();
        rig.on(Event.foreground(true));
        rig.on(Event.available(PHYSICAL, CELL));
        rig.on(Event.shape(PHYSICAL, CELL, CELL_TOWER_A));
        rig.advance(LinkMachine.BASELINE_MS);
        rig.host = Host.REACHABLE;
        long handoff = rig.clock.now();
        rig.on(Event.shape(PHYSICAL, CELL, CELL_TOWER_B));
        assertEquals(Phase.RACING, rig.machine.phase());
        assertEquals(Long.valueOf(handoff), rig.dialedAt.get(0));
        untilLive(rig, 1_000);
        assertTrue(rig.effects.contains(Effect.dropLive()));
    }

    /** T4: Wi-Fi and 5G flapping, six events in three seconds. */
    @Test
    public void aFlappingSignalNeverHasMoreThanTwoDialsAndNeverLandsACancelledOne() {
        LinkRig rig = LinkRig.liveOnWifiAndCell();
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
        rig.on(Event.shape(DEFAULT, VPN, VPN_UP));
        assertTrue("at most two in flight: " + rig.mostInFlight, rig.mostInFlight <= LinkMachine.MAX_RACERS);
        rig.host = Host.REACHABLE;
        untilLive(rig, 6_000);
        assertCancelledNeverLanded(rig);
    }

    /** T5: five minutes with no network cost nothing; its return dials at once. */
    @Test
    public void fiveMinutesWithoutANetworkMakeNoDialsAndItsReturnDialsAtOnce() {
        LinkRig rig = LinkRig.liveOnWifi();
        rig.on(Event.lost(PHYSICAL, WIFI));
        rig.advance(5 * 60_000);
        assertEquals(0, rig.dialedAt.size());
        assertEquals(Phase.NO_NETWORK, rig.machine.phase());
        long back = rig.clock.now();
        rig.on(Event.available(PHYSICAL, CELL));
        assertEquals(Long.valueOf(back), rig.dialedAt.get(0));
    }

    /** T6: early in a dead spot the signal returns with no event; the ladder's next dial finds it. */
    @Test
    public void theSignalReturningEarlyInADeadSpotIsLiveWithinTwoSeconds() {
        LinkRig rig = LinkRig.liveOnWifiAndCell();
        rig.host = Host.BLACKHOLE;
        rig.on(Event.liveLost());
        rig.advance(5_000);
        rig.host = Host.REACHABLE;
        long took = untilLive(rig, 3_000);
        assertTrue("live " + took + " ms after the signal returned", took <= 2_000);
    }

    /** T7: blips shorter than the mark's wait never show it. */
    @Test
    public void aBlipUnderSevenHundredMillisecondsNeverShowsTheMark() {
        LinkRig rig = LinkRig.liveOnWifiAndCell();
        rig.on(Event.lost(PHYSICAL, WIFI));
        assertTrue("input is held back meanwhile", rig.machine.inDoubt());
        for (int i = 0; i < 8; i++) {
            rig.advance(50);
            assertFalse(rig.machine.down());
        }
        rig.on(Event.heard(60, false));
        assertEquals(Phase.LIVE, rig.machine.phase());
        assertFalse(rig.armed(Timer.MARK));
        assertFalse(rig.machine.down());
    }

    /** T8: bandwidth and signal updates arrive as the same shape; they never reset or dial. */
    @Test
    public void noisyCapabilityUpdatesNeitherDialNorRestartTheLadder() {
        LinkRig rig = LinkRig.liveOnWifiAndCell();
        rig.on(Event.shape(PHYSICAL, WIFI, CELL_TOWER_A));
        rig.host = Host.BLACKHOLE;
        rig.on(Event.liveLost());
        rig.advance(LinkRig.ATTEMPT_MS + LinkLadder.STEPS_MS[1] + LinkRig.ATTEMPT_MS);
        assertEquals(Phase.BACKOFF, rig.machine.phase());
        int dials = rig.dialedAt.size();
        for (int i = 0; i < 20; i++) rig.on(Event.shape(PHYSICAL, WIFI, CELL_TOWER_A));
        assertEquals("the same shape dials nothing", dials, rig.dialedAt.size());
        assertTrue("its step still pending", rig.armed(Timer.RETRY));
        // A real change (the network validated again, with a new address) dials at once.
        rig.on(Event.shape(PHYSICAL, WIFI, CELL_TOWER_B));
        assertEquals(dials + 1, rig.dialedAt.size());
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
