package dev.herdr.android;

import static dev.herdr.android.LinkMachine.Effect.cancel;
import static dev.herdr.android.LinkMachine.Effect.closeParked;
import static dev.herdr.android.LinkMachine.Effect.dial;
import static dev.herdr.android.LinkMachine.Effect.dropLive;
import static dev.herdr.android.LinkMachine.Effect.land;
import static dev.herdr.android.LinkMachine.Effect.park;
import static dev.herdr.android.LinkMachine.Effect.unpark;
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

import org.junit.Test;

import java.util.Arrays;
import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * LinkMachine's decisions as a table: a machine brought to a phase, one event, the phase after
 * and what the activity is asked to do (timers aside; the scenarios time those). Then the rules
 * no row may break, checked over every starting point and event.
 */
public class LinkMachineTest {
    private static final long OTHER_NET = 7;
    private static final NetShape WIFI_HOME = new NetShape(true, 1 << 1, "192.168.1.20/24");
    private static final NetShape WIFI_NEW_ADDRESS = new NetShape(true, 1 << 1, "192.168.1.31/24");

    private static final class Row {
        final String name;
        final Supplier<LinkRig> from;
        final Function<LinkRig, List<Effect>> event;
        final Phase phase;
        final List<Effect> effects;

        Row(String name, Supplier<LinkRig> from, Function<LinkRig, List<Effect>> event, Phase phase,
                Effect... effects) {
            this.name = name;
            this.from = from;
            this.event = event;
            this.phase = phase;
            this.effects = Arrays.asList(effects);
        }
    }

    private static Function<LinkRig, List<Effect>> on(Event event) {
        return rig -> rig.act(event);
    }

    private static Function<LinkRig, List<Effect>> fire(Timer timer) {
        return rig -> rig.fire(timer);
    }

    // Starting points. Each leaves the clock just past the callbacks' starting report.

    static LinkRig offScreen() {
        return new LinkRig();
    }

    /** Live over Wi-Fi with cellular up: losing Wi-Fi leaves a network. */
    static LinkRig live() {
        return LinkRig.liveOnWifiAndCell();
    }

    static LinkRig liveOnWifiOnly() {
        return LinkRig.liveOnWifi();
    }

    static LinkRig liveShaped() {
        LinkRig rig = live();
        rig.on(Event.shape(PHYSICAL, WIFI, WIFI_HOME));
        return rig;
    }

    /** Wi-Fi lost under a live link, cellular left: racing, spare #1 dialled. */
    static LinkRig racing() {
        LinkRig rig = live();
        rig.on(Event.lost(PHYSICAL, WIFI));
        return rig;
    }

    /** On screen with no session: attempt #1 in flight. */
    static LinkRig dialing() {
        LinkRig rig = new LinkRig();
        rig.on(Event.foreground(false));
        rig.on(Event.available(PHYSICAL, WIFI));
        rig.advance(LinkMachine.BASELINE_MS);
        return rig;
    }

    static LinkRig dialingTwo() {
        LinkRig rig = dialing();
        rig.on(Event.available(PHYSICAL, OTHER_NET));
        return rig;
    }

    /** Attempt #1 failed: the next waits 250 ms. */
    static LinkRig backoff() {
        LinkRig rig = dialing();
        rig.on(Event.failed(1));
        return rig;
    }

    static LinkRig noNetwork() {
        LinkRig rig = dialing();
        rig.on(Event.lost(PHYSICAL, WIFI));
        return rig;
    }

    static LinkRig parked() {
        LinkRig rig = live();
        rig.advance(1_000);
        rig.on(Event.background());
        return rig;
    }

    static LinkRig parkedInDoubt() {
        LinkRig rig = parked();
        rig.on(Event.available(PHYSICAL, OTHER_NET));
        return rig;
    }

    /** Parked, and back past the park's time without its timer having run (a frozen process). */
    static LinkRig parkedFrozen() {
        LinkRig rig = parked();
        rig.dropTimers();
        rig.clock.set(rig.clock.now() + LinkMachine.PARK_MS);
        return rig;
    }

    static LinkRig switching() {
        LinkRig rig = live();
        rig.on(Event.hostChanged());
        return rig;
    }

    static LinkRig stopped() {
        LinkRig rig = live();
        rig.on(Event.hostGone());
        return rig;
    }

    private static final Row[] TABLE = {
        new Row("off screen, shown without a session: dials at once", LinkMachineTest::offScreen,
                on(Event.foreground(false)), Phase.DIALING, dial(1)),
        new Row("off screen, shown with a handed-over session", LinkMachineTest::offScreen,
                on(Event.foreground(true)), Phase.LIVE),
        new Row("off screen ignores networks", LinkMachineTest::offScreen,
                on(Event.available(PHYSICAL, OTHER_NET)), Phase.OFF_SCREEN),
        new Row("off screen ignores silence", LinkMachineTest::offScreen,
                on(Event.heard(60_000, false)), Phase.OFF_SCREEN),
        new Row("off screen closes a listed attempt it does not know", LinkMachineTest::offScreen,
                on(Event.listed(3)), Phase.OFF_SCREEN, cancel(3)),
        new Row("off screen, a switch that finished is parked", LinkMachineTest::offScreen,
                on(Event.adopted()), Phase.PARKED, park()),

        new Row("live, a new network races a spare", LinkMachineTest::live,
                on(Event.available(PHYSICAL, OTHER_NET)), Phase.RACING, dial(1)),
        new Row("live, Wi-Fi lost with cellular left races a spare", LinkMachineTest::live,
                on(Event.lost(PHYSICAL, WIFI)), Phase.RACING, dial(1)),
        new Row("live, the default network changes (the VPN) races a spare", LinkMachineTest::live,
                on(Event.available(DEFAULT, VPN)), Phase.RACING, dial(1)),
        new Row("live, the last network lost: in doubt, nothing to dial over", LinkMachineTest::liveOnWifiOnly,
                on(Event.lost(PHYSICAL, WIFI)), Phase.RACING),
        new Row("live, two missed refreshes race a spare", LinkMachineTest::live,
                on(Event.heard(LinkMachine.SILENT_MS, false)), Phase.RACING, dial(1)),
        new Row("live, one missed refresh is normal", LinkMachineTest::live,
                on(Event.heard(LinkMachine.SILENT_MS - 1, false)), Phase.LIVE),
        new Row("live, silence while an operation waits on the core is normal", LinkMachineTest::live,
                on(Event.heard(60_000, true)), Phase.LIVE),
        new Row("live, the same shape again is no change", LinkMachineTest::liveShaped,
                on(Event.shape(PHYSICAL, WIFI, WIFI_HOME)), Phase.LIVE),
        new Row("live, a new address on the network races a spare", LinkMachineTest::liveShaped,
                on(Event.shape(PHYSICAL, WIFI, WIFI_NEW_ADDRESS)), Phase.RACING, dial(1)),
        new Row("live, the session ended by itself: dial at once", LinkMachineTest::live,
                on(Event.liveLost()), Phase.DIALING, dial(1)),
        new Row("live, leaving the screen parks it", LinkMachineTest::live,
                on(Event.background()), Phase.PARKED, park()),
        new Row("live, another computer picked", LinkMachineTest::live,
                on(Event.hostChanged()), Phase.SWITCHING),
        new Row("live, Reconnect does nothing", LinkMachineTest::live,
                on(Event.userRetry()), Phase.LIVE),

        new Row("racing, the old link spoke after the doubt: it stays", LinkMachineTest::racing,
                on(Event.heard(5, false)), Phase.LIVE, cancel(1)),
        new Row("racing, the old link last spoke before the doubt", LinkMachineTest::racing,
                on(Event.heard(20, false)), Phase.RACING),
        new Row("racing, the spare listed first: the old link is dropped, the spare lands",
                LinkMachineTest::racing, on(Event.listed(1)), Phase.DIALING,
                dropLive(), land(1)),
        new Row("racing, the spare failed: another after the ladder's step", LinkMachineTest::racing,
                on(Event.failed(1)), Phase.RACING),
        new Row("racing, the old link ended: the spare carries on", LinkMachineTest::racing,
                on(Event.liveLost()), Phase.DIALING),
        new Row("racing, another network event adds a racer", LinkMachineTest::racing,
                on(Event.available(PHYSICAL, OTHER_NET)), Phase.RACING, dial(2)),
        new Row("racing, leaving the screen parks the link in doubt", LinkMachineTest::racing,
                on(Event.background()), Phase.PARKED, cancel(1), park()),
        new Row("racing, no proof by the deadline: the old link is dropped", LinkMachineTest::racing,
                fire(Timer.DEADLINE), Phase.DIALING, dropLive()),
        new Row("racing, the last network lost: the spare is cancelled", LinkMachineTest::racing,
                on(Event.lost(PHYSICAL, CELL)), Phase.RACING, cancel(1)),
        new Row("racing, Reconnect while a spare runs", LinkMachineTest::racing,
                on(Event.userRetry()), Phase.RACING),

        new Row("dialing, listed: it lands", LinkMachineTest::dialing,
                on(Event.listed(1)), Phase.DIALING, land(1)),
        new Row("dialing, failed: back off", LinkMachineTest::dialing,
                on(Event.failed(1)), Phase.BACKOFF),
        new Row("dialing, a network event adds a racer", LinkMachineTest::dialing,
                on(Event.available(PHYSICAL, OTHER_NET)), Phase.DIALING, dial(2)),
        new Row("dialing two, a third racer replaces the oldest", LinkMachineTest::dialingTwo,
                on(Event.available(PHYSICAL, 8)), Phase.DIALING, cancel(1), dial(3)),
        new Row("dialing, the last network lost", LinkMachineTest::dialing,
                on(Event.lost(PHYSICAL, WIFI)), Phase.NO_NETWORK, cancel(1)),
        new Row("dialing, a switch's session adopted", LinkMachineTest::dialing,
                on(Event.adopted()), Phase.LIVE, cancel(1)),
        new Row("dialing, leaving the screen", LinkMachineTest::dialing,
                on(Event.background()), Phase.OFF_SCREEN, cancel(1)),
        new Row("dialing, a stale attempt listed is closed", LinkMachineTest::dialing,
                on(Event.listed(9)), Phase.DIALING, cancel(9)),
        new Row("dialing, Reconnect while one runs", LinkMachineTest::dialing,
                on(Event.userRetry()), Phase.DIALING),
        new Row("dialing, silence has no link to judge", LinkMachineTest::dialing,
                on(Event.heard(9_000, false)), Phase.DIALING),
        new Row("dialing, a dead link's late report", LinkMachineTest::dialing,
                on(Event.liveLost()), Phase.DIALING),

        new Row("backoff, the step is over: dial", LinkMachineTest::backoff,
                fire(Timer.RETRY), Phase.DIALING, dial(2)),
        new Row("backoff, a network event dials at once", LinkMachineTest::backoff,
                on(Event.available(PHYSICAL, OTHER_NET)), Phase.DIALING, dial(2)),
        new Row("backoff, Reconnect dials at once", LinkMachineTest::backoff,
                on(Event.userRetry()), Phase.DIALING, dial(2)),
        new Row("backoff, the last network lost", LinkMachineTest::backoff,
                on(Event.lost(PHYSICAL, WIFI)), Phase.NO_NETWORK),
        new Row("backoff, a network's first shape is no change", LinkMachineTest::backoff,
                on(Event.shape(PHYSICAL, WIFI, WIFI_HOME)), Phase.BACKOFF),

        new Row("no network, one arrives: dial at once", LinkMachineTest::noNetwork,
                on(Event.available(PHYSICAL, OTHER_NET)), Phase.DIALING, dial(2)),
        new Row("no network, Reconnect has nothing to dial over", LinkMachineTest::noNetwork,
                on(Event.userRetry()), Phase.NO_NETWORK),
        new Row("no network, silence", LinkMachineTest::noNetwork,
                on(Event.heard(60_000, false)), Phase.NO_NETWORK),

        new Row("parked, back within the minute: shown again, its proof awaited", LinkMachineTest::parked,
                on(Event.foreground(true)), Phase.RACING, unpark()),
        new Row("parked, a network event only marks it in doubt", LinkMachineTest::parked,
                on(Event.available(PHYSICAL, OTHER_NET)), Phase.PARKED),
        new Row("parked in doubt, back: a spare at once", LinkMachineTest::parkedInDoubt,
                on(Event.foreground(true)), Phase.RACING, unpark(), dial(1)),
        new Row("parked, the minute is over: closed", LinkMachineTest::parked,
                fire(Timer.PARK), Phase.OFF_SCREEN, closeParked()),
        new Row("parked, back after the minute without its timer: closed, then a dial",
                LinkMachineTest::parkedFrozen, on(Event.foreground(true)), Phase.DIALING, closeParked(), dial(1)),
        new Row("parked, its session ended meanwhile", LinkMachineTest::parked,
                on(Event.liveLost()), Phase.OFF_SCREEN),

        new Row("switching, the switch's session adopted", LinkMachineTest::switching,
                on(Event.adopted()), Phase.LIVE),
        new Row("switching, the switch failed: dial", LinkMachineTest::switching,
                on(Event.liveLost()), Phase.DIALING, dial(1)),
        new Row("switching ignores networks", LinkMachineTest::switching,
                on(Event.available(PHYSICAL, OTHER_NET)), Phase.SWITCHING),
        new Row("switching closes a late listed attempt", LinkMachineTest::switching,
                on(Event.listed(1)), Phase.SWITCHING, cancel(1)),

        new Row("stopped, Reconnect dials", LinkMachineTest::stopped,
                on(Event.userRetry()), Phase.DIALING, dial(1)),
        new Row("stopped ignores networks", LinkMachineTest::stopped,
                on(Event.available(PHYSICAL, OTHER_NET)), Phase.STOPPED),
    };

    @Test
    public void everyPhaseAnswersItsEventsAsTheTableSays() {
        for (Row row : TABLE) {
            LinkRig rig = row.from.get();
            rig.advance(10);
            List<Effect> got = row.event.apply(rig);
            assertEquals(row.name + ": effects", row.effects, got);
            assertEquals(row.name + ": phase", row.phase, rig.machine.phase());
        }
    }

    /** Every event a rig can get, for the rules below. */
    private static final List<Function<LinkRig, List<Effect>>> EVENTS = Arrays.asList(
            on(Event.foreground(false)), on(Event.foreground(true)), on(Event.background()),
            on(Event.available(PHYSICAL, OTHER_NET)), on(Event.available(DEFAULT, VPN)),
            on(Event.lost(PHYSICAL, WIFI)), on(Event.lost(PHYSICAL, CELL)), on(Event.lost(DEFAULT, VPN)),
            on(Event.shape(PHYSICAL, WIFI, WIFI_HOME)), on(Event.shape(PHYSICAL, WIFI, WIFI_NEW_ADDRESS)),
            on(Event.heard(0, false)), on(Event.heard(LinkMachine.SILENT_MS, false)),
            on(Event.heard(60_000, true)), on(Event.liveLost()), on(Event.adopted()), on(Event.listed(1)),
            on(Event.listed(2)), on(Event.failed(1)), on(Event.listed(99)), on(Event.failed(99)),
            on(Event.userRetry()), on(Event.hostChanged()), on(Event.hostGone()),
            rig -> rig.on(Event.timer(Timer.RETRY, 12_345)));

    private static final List<Supplier<LinkRig>> STARTS = Arrays.asList(
            LinkMachineTest::offScreen, LinkMachineTest::live, LinkMachineTest::liveOnWifiOnly,
            LinkMachineTest::liveShaped, LinkMachineTest::racing, LinkMachineTest::dialing,
            LinkMachineTest::dialingTwo, LinkMachineTest::backoff, LinkMachineTest::noNetwork,
            LinkMachineTest::parked, LinkMachineTest::parkedInDoubt, LinkMachineTest::parkedFrozen,
            LinkMachineTest::switching, LinkMachineTest::stopped);

    @Test
    public void noEventDialsWithoutANetworkOffScreenOrBeyondTwoRacers() {
        for (int s = 0; s < STARTS.size(); s++) {
            for (int e = 0; e < EVENTS.size(); e++) {
                LinkRig rig = STARTS.get(s).get();
                rig.advance(10);
                List<Effect> got = EVENTS.get(e).apply(rig);
                String where = "start " + s + ", event " + e + ": " + got;
                boolean dialed = got.stream().anyMatch(effect -> effect.kind == EffectKind.DIAL);
                Phase after = rig.machine.phase();
                if (dialed) {
                    assertFalse(where + " dialed with no network", rig.machine.offline());
                    assertTrue(where + " dialed in " + after,
                            after == Phase.DIALING || after == Phase.RACING);
                }
                assertTrue(where + " has " + rig.inFlight, rig.inFlight.size() <= LinkMachine.MAX_RACERS);
            }
        }
    }

    @Test
    public void aTimerArmedAgainAnswersOnlyItsNewestArming() {
        LinkRig rig = backoff();
        // A stale token (an arming since superseded) changes nothing.
        assertEquals(Arrays.asList(), rig.act(Event.timer(Timer.RETRY, 0)));
        assertEquals(Phase.BACKOFF, rig.machine.phase());
        assertEquals(Arrays.asList(dial(2)), rig.fire(Timer.RETRY));
    }

    @Test
    public void theMarkWaitsBeforeADoubtShowsAndShowsAtOnceWithoutALink() {
        LinkRig rig = racing();
        assertTrue(rig.machine.inDoubt());
        assertFalse("a blip shows nothing", rig.machine.down());
        rig.advance(LinkMachine.MARK_MS);
        assertTrue(rig.machine.down());
        assertTrue(dialing().machine.down());
        assertFalse(live().machine.down());
    }
}
