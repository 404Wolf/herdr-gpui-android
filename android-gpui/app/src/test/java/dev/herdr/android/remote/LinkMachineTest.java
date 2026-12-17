package dev.herdr.android;

import static dev.herdr.android.LinkMachine.Effect.cancel;
import static dev.herdr.android.LinkMachine.Effect.closeParked;
import static dev.herdr.android.LinkMachine.Effect.dial;
import static dev.herdr.android.LinkMachine.Effect.dropLive;
import static dev.herdr.android.LinkMachine.Effect.land;
import static dev.herdr.android.LinkMachine.Effect.networkChanged;
import static dev.herdr.android.LinkMachine.Effect.park;
import static dev.herdr.android.LinkMachine.Effect.probe;
import static dev.herdr.android.LinkMachine.Effect.unpark;
import static dev.herdr.android.LinkMachine.Source.DEFAULT;
import static dev.herdr.android.LinkMachine.Source.PHYSICAL;
import static dev.herdr.android.LinkRig.CELL;
import static dev.herdr.android.LinkRig.OLD;
import static dev.herdr.android.LinkRig.VPN;
import static dev.herdr.android.LinkRig.WIFI;
import static dev.herdr.android.LinkRig.nets;
import static dev.herdr.android.LinkRig.none;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import dev.herdr.android.LinkMachine.Effect;
import dev.herdr.android.LinkMachine.EffectKind;
import dev.herdr.android.LinkMachine.Event;
import dev.herdr.android.LinkMachine.NetShape;
import dev.herdr.android.LinkMachine.Phase;
import dev.herdr.android.LinkMachine.Source;
import dev.herdr.android.LinkMachine.Timer;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * LinkMachine's decisions as a table: a machine brought to a phase, one event, the phase after
 * and what the activity is asked to do (timers aside; the scenarios time those). Then the rules
 * no event may break, over random sequences from every phase; then the sequences the review of
 * the first version found stuck or wrong.
 */
public class LinkMachineTest {
    private static final long OTHER_NET = 7_000;
    /** A session that is not the one on screen. */
    private static final long STRANGER = 99;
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

    /** Wi-Fi lost under a live link that no longer answers, cellular left: racing, spare #1 dialled. */
    static LinkRig racing() {
        LinkRig rig = live();
        rig.oldAlive = false;
        rig.on(Event.lost(PHYSICAL, WIFI));
        return rig;
    }

    /** The only network lost under a live link: racing out its grace, nothing to dial over. */
    static LinkRig racingOffline() {
        LinkRig rig = liveOnWifiOnly();
        rig.oldAlive = false;
        rig.on(Event.lost(PHYSICAL, WIFI));
        return rig;
    }

    /** On screen with no session: attempt #1 in flight. */
    static LinkRig dialing() {
        LinkRig rig = new LinkRig();
        rig.on(Event.foreground(0, nets(WIFI)));
        rig.on(Event.available(PHYSICAL, WIFI));
        rig.advance(LinkMachine.BASELINE_MS);
        return rig;
    }

    static LinkRig dialingTwo() {
        LinkRig rig = dialing();
        rig.on(Event.available(PHYSICAL, OTHER_NET));
        return rig;
    }

    /** Attempt #1 reached the list: it is landing. */
    static LinkRig landing() {
        LinkRig rig = dialing();
        rig.on(Event.listed(1));
        return rig;
    }

    /** Attempt #1 failed: the next waits for the ladder. */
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
                on(Event.foreground(0, nets(WIFI))), Phase.DIALING, dial(1)),
        new Row("off screen, shown with Home's session", LinkMachineTest::offScreen,
                on(Event.foreground(OLD, nets(WIFI))), Phase.LIVE),
        new Row("off screen, shown with Home's session but no network: in doubt, not live", LinkMachineTest::offScreen,
                on(Event.foreground(OLD, none())), Phase.RACING),
        new Row("off screen, shown with no network: nothing dials", LinkMachineTest::offScreen,
                on(Event.foreground(0, none())), Phase.NO_NETWORK),
        new Row("off screen ignores networks", LinkMachineTest::offScreen,
                on(Event.available(PHYSICAL, OTHER_NET)), Phase.OFF_SCREEN),
        new Row("off screen ignores silence", LinkMachineTest::offScreen,
                on(Event.heard(OLD, 60_000)), Phase.OFF_SCREEN),
        new Row("off screen ignores an attempt it does not know", LinkMachineTest::offScreen,
                on(Event.listed(3)), Phase.OFF_SCREEN),
        new Row("off screen, a switch that finished is parked", LinkMachineTest::offScreen,
                on(Event.adopted(9)), Phase.PARKED, park(9)),

        new Row("live, a new network probes and races a spare", LinkMachineTest::live,
                on(Event.available(PHYSICAL, OTHER_NET)), Phase.RACING, networkChanged(), probe(OLD, 1), dial(1)),
        new Row("live, Wi-Fi lost with cellular left probes and races a spare", LinkMachineTest::live,
                on(Event.lost(PHYSICAL, WIFI)), Phase.RACING, networkChanged(), probe(OLD, 1), dial(1)),
        new Row("live, the default network changes (the VPN)", LinkMachineTest::live,
                on(Event.available(DEFAULT, VPN)), Phase.RACING, networkChanged(), probe(OLD, 1), dial(1)),
        new Row("live, the last network lost: in doubt, nothing to dial or probe over", LinkMachineTest::liveOnWifiOnly,
                on(Event.lost(PHYSICAL, WIFI)), Phase.RACING),
        new Row("live, two missed pings", LinkMachineTest::live,
                on(Event.heard(OLD, LinkMachine.SILENT_MS)), Phase.RACING, probe(OLD, 1), dial(1)),
        new Row("live, one missed ping is normal", LinkMachineTest::live,
                on(Event.heard(OLD, LinkMachine.SILENT_MS - 1)), Phase.LIVE),
        new Row("live, another session's silence", LinkMachineTest::live,
                on(Event.heard(STRANGER, 60_000)), Phase.LIVE),
        new Row("live, the same shape again is no change", LinkMachineTest::liveShaped,
                on(Event.shape(PHYSICAL, WIFI, WIFI_HOME)), Phase.LIVE),
        new Row("live, a new address on the network", LinkMachineTest::liveShaped,
                on(Event.shape(PHYSICAL, WIFI, WIFI_NEW_ADDRESS)), Phase.RACING, networkChanged(), probe(OLD, 1),
                dial(1)),
        new Row("live, the session ended by itself: dial at once", LinkMachineTest::live,
                on(Event.liveLost(OLD)), Phase.DIALING, dial(1)),
        new Row("live, another session ended", LinkMachineTest::live,
                on(Event.liveLost(STRANGER)), Phase.LIVE),
        new Row("live, leaving the screen parks it", LinkMachineTest::live,
                on(Event.background()), Phase.PARKED, park(OLD)),
        new Row("live, another computer picked", LinkMachineTest::live,
                on(Event.hostChanged()), Phase.SWITCHING),
        new Row("live, Reconnect does nothing", LinkMachineTest::live,
                on(Event.userRetry()), Phase.LIVE),

        new Row("racing, the probe came back: the old link stays", LinkMachineTest::racing,
                on(Event.proved(OLD, 1)), Phase.LIVE, cancel(1)),
        new Row("racing, an older probe's answer is no proof", LinkMachineTest::racing,
                on(Event.proved(OLD, 0)), Phase.RACING),
        new Row("racing, another session's proof", LinkMachineTest::racing,
                on(Event.proved(STRANGER, 1)), Phase.RACING),
        new Row("racing, a read is no proof", LinkMachineTest::racing,
                on(Event.heard(OLD, 0)), Phase.RACING),
        new Row("racing, the spare listed first: the old link is dropped, the spare lands",
                LinkMachineTest::racing, on(Event.listed(1)), Phase.DIALING, dropLive(OLD), land(1)),
        new Row("racing, the spare failed: the ladder's next dial is pending", LinkMachineTest::racing,
                on(Event.failed(1)), Phase.RACING),
        new Row("racing, the old link ended: the spare carries on", LinkMachineTest::racing,
                on(Event.liveLost(OLD)), Phase.DIALING),
        new Row("racing, another network event probes again and adds a racer", LinkMachineTest::racing,
                on(Event.available(PHYSICAL, OTHER_NET)), Phase.RACING, networkChanged(), probe(OLD, 2), dial(2)),
        new Row("racing, leaving the screen parks the link in doubt", LinkMachineTest::racing,
                on(Event.background()), Phase.PARKED, cancel(1), park(OLD)),
        new Row("racing, the last network lost: the spare is cancelled", LinkMachineTest::racing,
                on(Event.lost(PHYSICAL, CELL)), Phase.RACING, cancel(1)),
        new Row("racing, Reconnect nudges a fresh spare", LinkMachineTest::racing,
                on(Event.userRetry()), Phase.RACING, dial(2)),
        new Row("racing with no network, the grace is over: dropped", LinkMachineTest::racingOffline,
                fire(Timer.GRACE), Phase.NO_NETWORK, dropLive(OLD)),
        new Row("racing with no network, one returns: probed over it, a spare dials",
                LinkMachineTest::racingOffline, on(Event.available(PHYSICAL, WIFI)), Phase.RACING,
                networkChanged(), probe(OLD, 1), dial(1)),

        new Row("dialing, listed: it lands", LinkMachineTest::dialing,
                on(Event.listed(1)), Phase.DIALING, land(1)),
        new Row("dialing, failed: back off", LinkMachineTest::dialing,
                on(Event.failed(1)), Phase.BACKOFF),
        new Row("dialing, a network event adds a racer", LinkMachineTest::dialing,
                on(Event.available(PHYSICAL, OTHER_NET)), Phase.DIALING, networkChanged(), dial(2)),
        new Row("dialing two, the second listed first: it lands, the first is cancelled", LinkMachineTest::dialingTwo,
                on(Event.listed(2)), Phase.DIALING, cancel(1), land(2)),
        new Row("dialing two, a third racer replaces the oldest", LinkMachineTest::dialingTwo,
                on(Event.available(PHYSICAL, 8L)), Phase.DIALING, networkChanged(), cancel(1), dial(3)),
        new Row("dialing, the last network lost", LinkMachineTest::dialing,
                on(Event.lost(PHYSICAL, WIFI)), Phase.NO_NETWORK, cancel(1)),
        new Row("no network, a switch's session adopted: in doubt until a network is back", LinkMachineTest::noNetwork,
                on(Event.adopted(9)), Phase.RACING),
        new Row("dialing, a switch's session adopted", LinkMachineTest::dialing,
                on(Event.adopted(9)), Phase.LIVE, cancel(1)),
        new Row("dialing, leaving the screen", LinkMachineTest::dialing,
                on(Event.background()), Phase.OFF_SCREEN, cancel(1)),
        new Row("dialing, an attempt it does not know", LinkMachineTest::dialing,
                on(Event.listed(9)), Phase.DIALING),
        new Row("dialing, Reconnect nudges a fresh dial", LinkMachineTest::dialing,
                on(Event.userRetry()), Phase.DIALING, dial(2)),
        new Row("dialing, the ladder's step: a dial in parallel", LinkMachineTest::dialing,
                fire(Timer.RETRY), Phase.DIALING, dial(2)),
        new Row("dialing, a dead link's late report", LinkMachineTest::dialing,
                on(Event.liveLost(OLD)), Phase.DIALING),

        new Row("landing, the same list again changes nothing", LinkMachineTest::landing,
                on(Event.listed(1)), Phase.DIALING),
        new Row("landing, it failed to attach: dial again at once", LinkMachineTest::landing,
                on(Event.failed(1)), Phase.DIALING, dial(2)),
        new Row("landing, a network event waits for it", LinkMachineTest::landing,
                on(Event.available(PHYSICAL, OTHER_NET)), Phase.DIALING, networkChanged()),
        new Row("landing, Reconnect gives up a stalled landing for a fresh dial", LinkMachineTest::landing,
                on(Event.userRetry()), Phase.DIALING, cancel(1), dial(2)),
        new Row("landing, past its deadline: given up, a fresh dial", LinkMachineTest::landing,
                fire(Timer.STALL), Phase.DIALING, cancel(1), dial(2)),
        new Row("landing, adopted", LinkMachineTest::landing,
                on(Event.adopted(LinkRig.handleOf(1))), Phase.LIVE),

        new Row("backoff, the step is over: dial", LinkMachineTest::backoff,
                fire(Timer.RETRY), Phase.DIALING, dial(2)),
        new Row("backoff, a network event dials at once", LinkMachineTest::backoff,
                on(Event.available(PHYSICAL, OTHER_NET)), Phase.DIALING, networkChanged(), dial(2)),
        new Row("backoff, Reconnect dials at once", LinkMachineTest::backoff,
                on(Event.userRetry()), Phase.DIALING, dial(2)),
        new Row("backoff, the last network lost", LinkMachineTest::backoff,
                on(Event.lost(PHYSICAL, WIFI)), Phase.NO_NETWORK),
        new Row("backoff, a network's first shape is no change", LinkMachineTest::backoff,
                on(Event.shape(PHYSICAL, WIFI, WIFI_HOME)), Phase.BACKOFF),

        new Row("no network, one arrives: dial at once", LinkMachineTest::noNetwork,
                on(Event.available(PHYSICAL, OTHER_NET)), Phase.DIALING, networkChanged(), dial(2)),
        new Row("no network, the VPN alone is no network", LinkMachineTest::noNetwork,
                on(Event.available(DEFAULT, VPN)), Phase.NO_NETWORK),
        new Row("no network, Reconnect has nothing to dial over", LinkMachineTest::noNetwork,
                on(Event.userRetry()), Phase.NO_NETWORK),

        new Row("parked, back within the minute: shown, probed, a spare later", LinkMachineTest::parked,
                on(Event.foreground(0, nets(WIFI, CELL))), Phase.RACING, unpark(OLD), probe(OLD, 1)),
        new Row("parked, a network event is told and marks it in doubt", LinkMachineTest::parked,
                on(Event.available(PHYSICAL, OTHER_NET)), Phase.PARKED, networkChanged()),
        new Row("parked in doubt, back: a spare at once", LinkMachineTest::parkedInDoubt,
                on(Event.foreground(0, nets(WIFI, CELL, OTHER_NET))), Phase.RACING, unpark(OLD), probe(OLD, 1),
                dial(1)),
        new Row("parked, back on other networks than it last heard of: a spare at once", LinkMachineTest::parked,
                on(Event.foreground(0, nets(CELL))), Phase.RACING, networkChanged(), unpark(OLD), probe(OLD, 1),
                dial(1)),
        new Row("parked, back with no network: in doubt out its grace, nothing to probe over", LinkMachineTest::parked,
                on(Event.foreground(0, none())), Phase.RACING, unpark(OLD)),
        new Row("parked, the minute is over: closed", LinkMachineTest::parked,
                fire(Timer.PARK), Phase.OFF_SCREEN, closeParked(OLD)),
        new Row("parked, back after the minute without its timer: closed, then a dial",
                LinkMachineTest::parkedFrozen, on(Event.foreground(0, nets(WIFI, CELL))), Phase.DIALING,
                closeParked(OLD), dial(1)),
        new Row("parked, its session ended meanwhile", LinkMachineTest::parked,
                on(Event.liveLost(OLD)), Phase.OFF_SCREEN),
        new Row("parked, another session ended", LinkMachineTest::parked,
                on(Event.liveLost(STRANGER)), Phase.PARKED),
        new Row("parked, a switch finished off screen replaces it", LinkMachineTest::parked,
                on(Event.adopted(9)), Phase.PARKED, closeParked(OLD), park(9)),

        new Row("switching, the switch's session adopted", LinkMachineTest::switching,
                on(Event.adopted(9)), Phase.LIVE),
        new Row("switching, the switch ended with no session: dial", LinkMachineTest::switching,
                on(Event.noSession()), Phase.DIALING, dial(1)),
        new Row("switching, the old session's end is not this link's", LinkMachineTest::switching,
                on(Event.liveLost(OLD)), Phase.SWITCHING),
        new Row("switching dials nothing on a network event, which is told", LinkMachineTest::switching,
                on(Event.available(PHYSICAL, OTHER_NET)), Phase.SWITCHING, networkChanged()),

        new Row("stopped, Reconnect dials", LinkMachineTest::stopped,
                on(Event.userRetry()), Phase.DIALING, dial(1)),
        new Row("stopped dials nothing on a network event, which is told", LinkMachineTest::stopped,
                on(Event.available(PHYSICAL, OTHER_NET)), Phase.STOPPED, networkChanged()),
    };

    @Test
    public void everyPhaseAnswersItsEventsAsTheTableSays() {
        List<String> wrong = new ArrayList<>();
        for (Row row : TABLE) {
            LinkRig rig = row.from.get();
            rig.advance(10);
            List<Effect> got = row.event.apply(rig);
            if (!row.effects.equals(got) || row.phase != rig.machine.phase()) {
                wrong.add(row.name + ": " + rig.machine.phase() + " " + got + ", not " + row.phase + " " + row.effects);
            }
        }
        assertEquals(String.join("\n", wrong), 0, wrong.size());
    }

    /**
     * Random sequences, from every phase: networks coming and going (both callbacks), polls and
     * probes about the session on screen and others, adoptions, dial results (for attempts in
     * flight and not), taps, lifecycle and time. After every event the rig checks
     * {@link LinkMachine#broken()} (one owner, never stuck) and that no dial went out with no
     * network; here, that input goes to the live session alone, a cancelled attempt never lands,
     * and every phase was met.
     */
    @Test
    public void randomSequencesFromEveryPhaseKeepTheRules() {
        Set<Phase> met = EnumSet.noneOf(Phase.class);
        List<Supplier<LinkRig>> starts = Arrays.asList(LinkMachineTest::offScreen, LinkMachineTest::live,
                LinkMachineTest::racing, LinkMachineTest::racingOffline, LinkMachineTest::dialing,
                LinkMachineTest::dialingTwo, LinkMachineTest::landing, LinkMachineTest::backoff,
                LinkMachineTest::noNetwork, LinkMachineTest::parked, LinkMachineTest::parkedFrozen,
                LinkMachineTest::switching, LinkMachineTest::stopped);
        long[] networks = {WIFI, CELL, OTHER_NET};
        NetShape[] shapes = {WIFI_HOME, WIFI_NEW_ADDRESS};
        for (int seed = 0; seed < 600; seed++) {
            Random random = new Random(seed);
            LinkRig rig = starts.get(seed % starts.size()).get();
            rig.host = LinkRig.Host.values()[random.nextInt(LinkRig.Host.values().length)];
            rig.oldAlive = random.nextBoolean();
            Set<Integer> cancelled = new HashSet<>();
            for (int step = 0; step < 80; step++) {
                met.add(rig.machine.phase());
                long owner = rig.machine.owner();
                long anyone = random.nextBoolean() ? owner : STRANGER;
                int attempt = rig.inFlight.isEmpty() || random.nextInt(4) == 0 ? 1 + random.nextInt(40)
                        : new ArrayList<>(rig.inFlight).get(random.nextInt(rig.inFlight.size()));
                long net = networks[random.nextInt(networks.length)];
                Source source = random.nextInt(3) == 0 ? DEFAULT : PHYSICAL;
                int before = rig.effects.size();
                switch (random.nextInt(19)) {
                    case 0: {
                        Set<Long> now = new HashSet<>();
                        for (long n : networks) if (random.nextBoolean()) now.add(n);
                        rig.on(Event.foreground(random.nextInt(4) == 0 ? 1 + random.nextInt(50) : 0, now));
                        break;
                    }
                    case 1: rig.on(Event.background()); break;
                    case 2: case 3: rig.on(Event.available(source, net)); break;
                    case 4: case 5: rig.on(Event.lost(source, net)); break;
                    case 6: rig.on(Event.shape(source, net, shapes[random.nextInt(shapes.length)])); break;
                    case 7: rig.on(Event.heard(anyone, random.nextInt(15_000))); break;
                    case 8: rig.on(Event.proved(anyone, random.nextInt(6))); break;
                    case 9: rig.on(Event.liveLost(anyone)); break;
                    case 10: rig.on(Event.adopted(random.nextBoolean() ? 1 + random.nextInt(50)
                            : LinkRig.handleOf(rig.machine.landing()))); break;
                    case 11: rig.on(Event.listed(attempt)); break;
                    case 12: rig.inFlight.remove(attempt); rig.on(Event.failed(attempt)); break;
                    case 13: rig.on(Event.userRetry()); break;
                    case 14: rig.on(random.nextBoolean() ? Event.hostChanged() : Event.noSession()); break;
                    case 15: if (random.nextInt(10) == 0) rig.on(Event.hostGone()); break;
                    default: rig.advance(random.nextInt(3_000));
                }
                for (Effect effect : rig.effects.subList(before, rig.effects.size())) {
                    if (effect.kind == EffectKind.CANCEL) cancelled.add(effect.attempt);
                    if (effect.kind == EffectKind.LAND) {
                        assertFalse("seed " + seed + ": #" + effect.attempt + " landed after its cancel",
                                cancelled.contains(effect.attempt));
                    }
                }
                LinkMachine machine = rig.machine;
                boolean live = machine.phase() == Phase.LIVE;
                assertEquals("seed " + seed + ": input to the owner only while live", live,
                        machine.inputAllowed(machine.owner()));
                assertFalse("seed " + seed + ": input to a stranger", machine.inputAllowed(STRANGER)
                        && machine.owner() != STRANGER);
                assertFalse(machine.inputAllowed(0));
            }
        }
        assertEquals("phases met", EnumSet.allOf(Phase.class), met);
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
        assertFalse(rig.machine.inputAllowed(OLD));
        assertFalse("a blip shows nothing", rig.machine.status().down());
        rig.advance(LinkMachine.MARK_MS);
        assertTrue(rig.machine.status().down());
        assertTrue(dialing().machine.status().down());
        assertFalse(live().machine.status().down());
    }

    @Test
    public void inputGoesOnlyToTheLiveSessionAndNeverWhileParkedOrInDoubt() {
        LinkRig rig = live();
        assertTrue(rig.machine.inputAllowed(OLD));
        assertFalse(rig.machine.inputAllowed(STRANGER));
        rig.on(Event.background());
        assertFalse("parked", rig.machine.inputAllowed(OLD));
        rig.on(Event.foreground(0, nets(WIFI, CELL)));
        assertFalse("back, until its probe comes back", rig.machine.inputAllowed(OLD));
        rig.advance(LinkRig.PROBE_RTT_MS);
        assertTrue(rig.machine.inputAllowed(OLD));
    }

    /** The review's stuck start: available, lost and available again within 200 ms of coming on screen. */
    @Test
    public void aNetworkReturningDuringTheStartingReportStillDialsAndEndsLiveOrDialing() {
        LinkRig rig = new LinkRig();
        rig.onScreen = OLD;
        rig.oldAlive = false;
        rig.on(Event.foreground(OLD, none()));
        rig.on(Event.available(PHYSICAL, WIFI));
        rig.advance(100);
        rig.on(Event.lost(PHYSICAL, WIFI));
        rig.advance(100);
        rig.on(Event.available(PHYSICAL, WIFI));
        assertEquals(Phase.RACING, rig.machine.phase());
        assertTrue("a deadline is pending", rig.armed(Timer.DEADLINE));
        assertTrue("a spare dials", rig.inFlight.size() >= 1);
        rig.advance(30_000);
        Phase end = rig.machine.phase();
        assertTrue(end + " after 30 s", end == Phase.DIALING || end == Phase.BACKOFF || end == Phase.LIVE);
        assertNull(rig.machine.broken());
    }

    @Test
    public void aColdLaunchWithNoNetworkDialsNothingUntilOneArrives() {
        LinkRig rig = new LinkRig();
        rig.on(Event.foreground(0, none()));
        rig.on(Event.available(DEFAULT, VPN));
        rig.advance(30_000);
        assertEquals(Phase.NO_NETWORK, rig.machine.phase());
        assertEquals(0, rig.dialedAt.size());
        rig.on(Event.available(PHYSICAL, CELL));
        assertEquals(1, rig.dialedAt.size());
    }

    @Test
    public void theVpnLeavingInTheGraceNeitherExtendsItNorDials() {
        LinkRig rig = racingOffline();
        rig.on(Event.available(DEFAULT, VPN));
        rig.on(Event.lost(DEFAULT, VPN));
        rig.advance(LinkMachine.GRACE_MS);
        assertEquals("no network at 500 ms", Phase.NO_NETWORK, rig.machine.phase());
        rig.on(Event.available(DEFAULT, VPN));
        assertEquals("the VPN alone is no network", Phase.NO_NETWORK, rig.machine.phase());
        assertEquals(0, rig.dialedAt.size());
    }

    @Test
    public void aHealthyIdleSessionAnswersItsProbeBeforeTheSpareListsAndKeepsTheScreen() {
        LinkRig rig = live();
        rig.host = LinkRig.Host.REACHABLE;
        rig.on(Event.lost(PHYSICAL, WIFI));
        long took = rig.untilLive(1_000);
        assertEquals("one round trip", LinkRig.PROBE_RTT_MS, took);
        assertTrue(rig.effects.contains(cancel(1)));
        assertFalse(rig.effects.contains(dropLive(OLD)));
        assertEquals(OLD, rig.machine.owner());
    }

    @Test
    public void aSpareThatListsFirstButFailsToAttachIsFollowedByAnotherDial() {
        LinkRig rig = racing();
        rig.on(Event.listed(1));
        assertEquals(0, rig.machine.owner());
        rig.inFlight.remove(1);
        rig.on(Event.failed(1));
        assertEquals(Arrays.asList(dial(1), dial(2)), dials(rig));
        assertEquals(Phase.DIALING, rig.machine.phase());
    }

    @Test
    public void aLossQueuedBehindLeavingTheScreenEndsTheParkedSessionAndComingBackDials() {
        LinkRig rig = live();
        // fail() ran on the poll thread and posted LIVE_LOST; onPause ran first.
        rig.on(Event.background());
        rig.on(Event.liveLost(OLD));
        assertEquals(Phase.OFF_SCREEN, rig.machine.phase());
        assertEquals(0, rig.machine.owner());
        rig.on(Event.foreground(0, nets(WIFI, CELL)));
        assertEquals(Phase.DIALING, rig.machine.phase());
        assertFalse("never unparked", rig.effects.contains(unpark(OLD)));
        assertFalse(rig.machine.inputAllowed(OLD));
    }

    @Test
    public void aBlackholedDialGivesItsSlotUpAndTheLadderDialsInParallel() {
        LinkRig rig = dialing();
        rig.host = LinkRig.Host.BLACKHOLE;
        long start = rig.dialedAt.get(0);
        rig.advance(6_000);
        assertTrue("never more than two in flight", rig.mostInFlight <= LinkMachine.MAX_RACERS);
        for (int i = 1; i < rig.dialedAt.size(); i++) {
            long gap = rig.dialedAt.get(i) - rig.dialedAt.get(i - 1);
            assertTrue("a dial at least every 2 s early on: " + rig.dialedAt, gap <= 2_000);
        }
        assertTrue(rig.dialedAt.size() + " dials in 6 s", rig.dialedAt.size() >= 5);
        assertEquals(start, (long) rig.dialedAt.get(0));
    }

    /**
     * Review of PR #135: the physical callback was refused when the terminal came on screen,
     * so Wi-Fi going meanwhile had no callback to say so. Once the callback registers, the
     * phone's networks then (none) are reconciled: Wi-Fi is lost, and nothing dials with no
     * network until one is back.
     */
    @Test
    public void aNetworkLostWhileItsCallbackWasRefusedIsReconciledWhenItRegisters() {
        LinkRig rig = new LinkRig();
        rig.host = LinkRig.Host.BLACKHOLE;
        rig.on(Event.foreground(0, nets(WIFI)));
        assertEquals(1, rig.dialedAt.size());
        // Wi-Fi goes with no callback; the registration's retry takes a second later.
        rig.advance(1_000);
        rig.on(Event.networks(none()));
        assertEquals(Phase.NO_NETWORK, rig.machine.phase());
        assertTrue("its dials cancelled", rig.inFlight.isEmpty());
        int dials = rig.dialedAt.size();
        rig.advance(5_000);
        assertEquals("no dial with no network", dials, rig.dialedAt.size());
        rig.on(Event.networks(nets(CELL)));
        assertEquals(dials + 1, rig.dialedAt.size());
        assertEquals(Phase.DIALING, rig.machine.phase());
    }

    /**
     * Review of PR #135: a probe sent over a path that then went (the last network lost while
     * racing) proves nothing; its late answer never makes the link live with no network. Only a
     * probe sent once a network is back can.
     */
    @Test
    public void aProbeAnsweredAfterTheLastNetworkWentIsNoProof() {
        LinkRig rig = live();
        rig.on(Event.lost(PHYSICAL, WIFI));
        assertTrue(rig.effects.contains(probe(OLD, 1)));
        // The last network goes before the answer, which then arrives (it was on its way).
        rig.on(Event.lost(PHYSICAL, CELL));
        assertEquals(Arrays.asList(), rig.act(Event.proved(OLD, 1)));
        assertEquals(Phase.RACING, rig.machine.phase());
        assertFalse(rig.machine.inputAllowed(OLD));
        assertTrue(rig.machine.armed(Timer.GRACE));
        // A network back: a new probe, and only its answer counts.
        assertEquals(Arrays.asList(networkChanged(), probe(OLD, 2), dial(2)),
                rig.act(Event.available(PHYSICAL, WIFI)));
        assertEquals(Arrays.asList(), rig.act(Event.proved(OLD, 1)));
        assertEquals(Phase.RACING, rig.machine.phase());
        assertEquals(Arrays.asList(cancel(2)), rig.act(Event.proved(OLD, 2)));
        assertTrue(rig.machine.inputAllowed(OLD));
    }

    /**
     * Review of PR #135: a landing has its own deadline, from its list on: a dial that listed
     * just before its dial deadline still has its time to attach, and one that never does is
     * given up then, never holding the link for the landing's whole focus wait.
     */
    @Test
    public void aLandingHasItsOwnDeadlineFromItsListOn() {
        LinkRig rig = dialing();
        rig.advance(rig.dialedAt.get(0) + LinkMachine.DIAL_DEADLINE_MS - 100 - rig.clock.now());
        rig.on(Event.listed(1));
        long listed = rig.clock.now();
        rig.advance(LinkMachine.LANDING_DEADLINE_MS - 1);
        assertEquals(1, rig.machine.landing());
        assertFalse(rig.effects.contains(cancel(1)));
        rig.advance(1);
        assertEquals(0, rig.machine.landing());
        assertTrue(rig.effects.contains(cancel(1)));
        assertEquals(listed + LinkMachine.LANDING_DEADLINE_MS, rig.clock.now());
    }

    /** A race's deadline, delivered late into the next race, is not that race's: it drops nothing. */
    @Test
    public void aDeadlineFromAnEarlierRaceNeverDropsTheNextOne() {
        LinkRig rig = live();
        rig.on(Event.lost(PHYSICAL, WIFI));
        int first = armedToken(rig, Timer.DEADLINE);
        rig.on(Event.proved(OLD, 1));
        rig.on(Event.available(PHYSICAL, WIFI));
        assertEquals(Phase.RACING, rig.machine.phase());
        assertTrue(armedToken(rig, Timer.DEADLINE) != first);
        assertEquals(Arrays.asList(), rig.act(Event.timer(Timer.DEADLINE, first)));
        assertEquals(Phase.RACING, rig.machine.phase());
        assertFalse(rig.effects.contains(dropLive(OLD)));
    }

    /**
     * The session's own input gate follows the machine: closed before anything else the moment
     * the link is in doubt or parked, opened once it is proved; a session the machine takes
     * while not live is closed at once (sessions start open).
     */
    @Test
    public void eachSessionsOwnInputGateClosesFirstAndOpensLast() {
        LinkRig rig = live();
        List<Effect> doubt = rig.on(Event.lost(PHYSICAL, WIFI));
        assertEquals(Effect.closeInput(OLD), doubt.get(0));
        List<Effect> proved = rig.on(Event.proved(OLD, 1));
        assertEquals(Effect.openInput(OLD), proved.get(proved.size() - 1));
        assertEquals(Effect.closeInput(OLD), rig.on(Event.background()).get(0));

        LinkRig offline = offScreen();
        assertEquals(Effect.closeInput(OLD), offline.on(Event.foreground(OLD, none())).get(0));

        LinkRig away = offScreen();
        List<Effect> parked = away.on(Event.adopted(9));
        assertEquals(Phase.PARKED, away.machine.phase());
        assertEquals(Effect.closeInput(9), parked.get(0));
    }

    private static int armedToken(LinkRig rig, Timer timer) {
        int token = -1;
        for (Effect effect : rig.effects) {
            if (effect.kind == EffectKind.ARM && effect.timer == timer) token = effect.token;
        }
        return token;
    }

    private static List<Effect> dials(LinkRig rig) {
        List<Effect> out = new ArrayList<>();
        for (Effect effect : rig.effects) if (effect.kind == EffectKind.DIAL) out.add(effect);
        return out;
    }
}
