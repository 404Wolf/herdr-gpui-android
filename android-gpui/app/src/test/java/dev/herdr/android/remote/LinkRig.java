package dev.herdr.android;

import dev.herdr.android.LinkMachine.Effect;
import dev.herdr.android.LinkMachine.EffectKind;
import dev.herdr.android.LinkMachine.Event;
import dev.herdr.android.LinkMachine.Source;
import dev.herdr.android.LinkMachine.Timer;
import dev.herdr.android.testing.FakeClock;
import dev.herdr.android.testing.FakeScheduler;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * A {@link LinkMachine} on a fake clock, standing in for the activity: armed timers fire when
 * the test advances time, and how the host answers dials is the test's {@link Host}. It records
 * every effect, the attempts in flight and when each dial went out.
 */
final class LinkRig {
    /** How the host answers a dial. */
    enum Host {
        /** The test answers each dial itself (listed or failed). */
        MANUAL,
        /** Unreachable: every dial fails after {@link #ATTEMPT_MS} (a tunnel, a dead spot). */
        BLACKHOLE,
        /** Reachable: every dial reaches the host's list after {@link #LIST_MS}, and lands {@link #ATTACH_MS} later. */
        REACHABLE
    }

    /** How long a dial into a dead path takes to give up. */
    static final long ATTEMPT_MS = 1_500;
    /** How long a dial takes to reach the host's list. */
    static final long LIST_MS = 400;
    /** How long a landed dial takes to attach its pane and be adopted. */
    static final long ATTACH_MS = 100;

    static final long WIFI = 101, CELL = 102, VPN = 900;

    final FakeClock clock = new FakeClock(0);
    final FakeScheduler scheduler = new FakeScheduler(clock);
    final LinkMachine machine = new LinkMachine(new LinkLadder(() -> 0.5));
    /** Every effect, in order. */
    final List<Effect> effects = new ArrayList<>();
    /** Attempts in flight (dialled or landing, not cancelled, failed or adopted). */
    final Set<Integer> inFlight = new LinkedHashSet<>();
    /** The most attempts ever in flight at once. */
    int mostInFlight;
    /** When each dial went out (uptime ms). */
    final List<Long> dialedAt = new ArrayList<>();
    private final Map<Timer, ScheduledFuture<?>> timers = new EnumMap<>(Timer.class);
    Host host = Host.MANUAL;

    /** A live session on screen over Wi-Fi alone, past the callbacks' starting report. */
    static LinkRig liveOnWifi() {
        LinkRig rig = new LinkRig();
        rig.on(Event.foreground(true));
        rig.on(Event.available(Source.PHYSICAL, WIFI));
        rig.advance(LinkMachine.BASELINE_MS);
        return rig;
    }

    /** A live session on screen over Wi-Fi with cellular up too. */
    static LinkRig liveOnWifiAndCell() {
        LinkRig rig = new LinkRig();
        rig.on(Event.foreground(true));
        rig.on(Event.available(Source.PHYSICAL, WIFI));
        rig.on(Event.available(Source.PHYSICAL, CELL));
        rig.advance(LinkMachine.BASELINE_MS);
        return rig;
    }

    /** Applies {@code event} now; returns its effects. */
    List<Effect> on(Event event) {
        List<Effect> out = machine.step(event, clock.now());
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

    /** Fires {@code timer} now, as armed. */
    List<Effect> fire(Timer timer) {
        ScheduledFuture<?> pending = timers.get(timer);
        if (pending == null) throw new AssertionError(timer + " is not armed");
        long before = effects.size();
        advance(pending.getDelay(TimeUnit.MILLISECONDS));
        return actions(effects.subList((int) before, effects.size()));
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

    /** The session the machine landed is now on screen. */
    void adopt() {
        int landed = machine.landing();
        inFlight.remove(landed);
        on(Event.adopted());
    }

    /** How many dials went out from {@code fromMs} on. */
    int dialsSince(long fromMs) {
        int count = 0;
        for (long at : dialedAt) if (at >= fromMs) count++;
        return count;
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
                    scheduler.schedule(() -> answer(attempt, false), ATTEMPT_MS, TimeUnit.MILLISECONDS);
                } else if (host == Host.REACHABLE) {
                    scheduler.schedule(() -> answer(attempt, true), LIST_MS, TimeUnit.MILLISECONDS);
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
