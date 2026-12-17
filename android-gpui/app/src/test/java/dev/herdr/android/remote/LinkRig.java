package dev.herdr.android;

import dev.herdr.android.LinkMachine.Effect;
import dev.herdr.android.LinkMachine.EffectKind;
import dev.herdr.android.LinkMachine.Event;
import dev.herdr.android.LinkMachine.Phase;
import dev.herdr.android.LinkMachine.Source;
import dev.herdr.android.LinkMachine.Timer;
import dev.herdr.android.testing.FakeClock;
import dev.herdr.android.testing.FakeScheduler;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * A {@link LinkMachine} on a fake clock, standing in for the activity and the network: armed
 * timers fire when the test advances time, the session on screen answers probes while
 * {@link #oldAlive} says so, and how the host answers dials is the test's {@link Host}. It
 * records every effect, the attempts in flight and when each dial went out. After every event
 * it checks {@link LinkMachine#broken()} and that no dial went out with no network.
 */
final class LinkRig {
    /** How the host answers a dial. */
    enum Host {
        /** The test answers each dial itself (listed or failed). */
        MANUAL,
        /**
         * Unreachable (a tunnel, a dead spot): a dial is never answered; the activity gives it
         * up after {@link #GIVE_UP_MS}, as its own wait for the list does.
         */
        BLACKHOLE,
        /** Reachable: a dial reaches the host's list after {@link #LIST_MS} and lands {@link #ATTACH_MS} later. */
        REACHABLE
    }

    /** The activity's own bound on a dial reaching the list (GpuiTerminalActivity.DIAL_MS). */
    static final long GIVE_UP_MS = 8_000;
    /** A dial reaching the host's list: TCP, SSH, authentication, hello and the first list. */
    static final long LIST_MS = 600;
    /** A landed dial attaching its pane and being adopted. */
    static final long ATTACH_MS = 200;
    /** One round trip of the session on screen: its probe's answer. */
    static final long PROBE_RTT_MS = 100;

    static final long WIFI = 101, CELL = 102, VPN = 900;
    /** The session on screen at the start (Home's, handed over). */
    static final long OLD = 7;

    final FakeClock clock = new FakeClock(0);
    final FakeScheduler scheduler = new FakeScheduler(clock);
    final LinkMachine machine = new LinkMachine(new LinkLadder(() -> 0.5));
    /** Every effect, in order. */
    final List<Effect> effects = new ArrayList<>();
    /** Attempts in flight (dialled or landing, not cancelled, failed or adopted). */
    final Set<Integer> inFlight = new LinkedHashSet<>();
    /** The most attempts ever in flight at once. */
    int mostInFlight;
    /** When each dial went out. */
    final List<Long> dialedAt = new ArrayList<>();
    /** The session the activity shows (0 for none): set by an adoption, cleared by a drop or close. */
    long onScreen;
    /** Whether the session on screen answers its probes. */
    boolean oldAlive = true;
    private final Map<Timer, ScheduledFuture<?>> timers = new EnumMap<>(Timer.class);
    Host host = Host.MANUAL;

    /** A live session on screen over Wi-Fi alone, past the callbacks' starting report. */
    static LinkRig liveOnWifi() {
        return liveOn(WIFI);
    }

    /** A live session on screen over Wi-Fi with cellular up too. */
    static LinkRig liveOnWifiAndCell() {
        return liveOn(WIFI, CELL);
    }

    /** Home's session handed over, on these networks, past the callbacks' starting report. */
    static LinkRig liveOn(Long... networks) {
        LinkRig rig = new LinkRig();
        rig.onScreen = OLD;
        rig.on(Event.foreground(OLD, Arrays.asList(networks)));
        for (long net : networks) rig.on(Event.available(Source.PHYSICAL, net));
        rig.advance(LinkMachine.BASELINE_MS);
        return rig;
    }

    static Set<Long> nets(Long... networks) {
        return new HashSet<>(Arrays.asList(networks));
    }

    static Set<Long> none() {
        return Collections.emptySet();
    }

    /** Applies {@code event} now; returns its effects. */
    List<Effect> on(Event event) {
        List<Effect> out = machine.step(event, clock.now());
        String broken = machine.broken();
        if (broken != null) throw new AssertionError("after " + event + ": " + broken + " " + out);
        for (Effect effect : out) {
            if (effect.kind == EffectKind.DIAL && !machine.network()) {
                throw new AssertionError("dialled with no network after " + event);
            }
        }
        effects.addAll(out);
        for (Effect effect : out) apply(effect);
        return out;
    }

    /** As {@link #on}, without the timer effects. */
    List<Effect> act(Event event) {
        return actions(on(event));
    }

    /** Moves time on, firing what falls due. */
    void advance(long ms) {
        scheduler.advance(ms);
    }

    /** Fires {@code timer} now, as armed; returns what it did, timers aside. */
    List<Effect> fire(Timer timer) {
        ScheduledFuture<?> pending = timers.get(timer);
        if (pending == null) throw new AssertionError(timer + " is not armed");
        int before = effects.size();
        advance(pending.getDelay(TimeUnit.MILLISECONDS));
        return actions(new ArrayList<>(effects.subList(before, effects.size())));
    }

    /** Pending timers never fire, as when a frozen process's messages run late (their tokens stale). */
    void dropTimers() {
        for (ScheduledFuture<?> pending : timers.values()) pending.cancel(false);
        timers.clear();
    }

    boolean armed(Timer timer) {
        ScheduledFuture<?> pending = timers.get(timer);
        return pending != null && !pending.isDone();
    }

    /** The session attempt {@code attempt} becomes once adopted. */
    static long handleOf(int attempt) {
        return 1_000 + attempt;
    }

    /** The session the machine landed is now on screen. */
    void adopt() {
        int landed = machine.landing();
        inFlight.remove(landed);
        onScreen = handleOf(landed);
        oldAlive = true;
        on(Event.adopted(onScreen));
    }

    /** How many dials went out from {@code fromMs} on. */
    int dialsSince(long fromMs) {
        int count = 0;
        for (long at : dialedAt) if (at >= fromMs) count++;
        return count;
    }

    /** Moves time on in 10 ms steps until the link is live; returns how long it took. */
    long untilLive(long mostMs) {
        long start = clock.now();
        while (machine.phase() != Phase.LIVE) {
            if (clock.now() - start > mostMs) {
                throw new AssertionError("not live within " + mostMs + " ms: " + machine.phase());
            }
            advance(10);
        }
        return clock.now() - start;
    }

    static List<Effect> actions(List<Effect> effects) {
        List<Effect> out = new ArrayList<>();
        for (Effect effect : effects) {
            if (effect.kind != EffectKind.ARM && effect.kind != EffectKind.DISARM) out.add(effect);
        }
        return out;
    }

    private void apply(Effect effect) {
        switch (effect.kind) {
            case ARM: {
                ScheduledFuture<?> old = timers.remove(effect.timer);
                if (old != null) old.cancel(false);
                final Timer timer = effect.timer;
                final int token = effect.token;
                timers.put(timer, scheduler.schedule(() -> { on(Event.timer(timer, token)); }, effect.delayMs,
                        TimeUnit.MILLISECONDS));
                break;
            }
            case DISARM: {
                ScheduledFuture<?> old = timers.remove(effect.timer);
                if (old != null) old.cancel(false);
                break;
            }
            case DIAL: {
                final int attempt = effect.attempt;
                inFlight.add(attempt);
                mostInFlight = Math.max(mostInFlight, inFlight.size());
                dialedAt.add(clock.now());
                if (host == Host.BLACKHOLE) {
                    scheduler.schedule(() -> { answer(attempt, false); }, GIVE_UP_MS, TimeUnit.MILLISECONDS);
                } else if (host == Host.REACHABLE) {
                    scheduler.schedule(() -> { answer(attempt, true); }, LIST_MS, TimeUnit.MILLISECONDS);
                }
                break;
            }
            case CANCEL:
                inFlight.remove(effect.attempt);
                break;
            case LAND: {
                final int attempt = effect.attempt;
                if (host == Host.REACHABLE) {
                    scheduler.schedule(() -> {
                        if (machine.landing() == attempt) adopt();
                    }, ATTACH_MS, TimeUnit.MILLISECONDS);
                }
                break;
            }
            case PROBE: {
                final long handle = effect.handle;
                final long probe = effect.probe;
                if (handle == onScreen && oldAlive) {
                    scheduler.schedule(() -> {
                        if (onScreen == handle && oldAlive) on(Event.proved(handle, probe));
                    }, PROBE_RTT_MS, TimeUnit.MILLISECONDS);
                }
                break;
            }
            case DROP_LIVE:
            case CLOSE_PARKED:
                if (effect.handle == onScreen) onScreen = 0;
                break;
            default:
        }
    }

    /** The host answers a dial still in flight. */
    private void answer(int attempt, boolean listed) {
        if (!inFlight.contains(attempt)) return;
        if (!listed) inFlight.remove(attempt);
        on(listed ? Event.listed(attempt) : Event.failed(attempt));
    }
}
