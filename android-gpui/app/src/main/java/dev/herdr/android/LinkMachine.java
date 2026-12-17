package dev.herdr.android;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * The link to a Herdr host while its terminal is on screen, as one reducer: every network
 * callback, poll observation, lifecycle change, attempt result and timer is an {@link Event};
 * {@link #step} moves the {@link Phase} and returns the {@link Effect}s the activity performs.
 * Nothing here touches Android, a socket or a clock, so every path is a JVM test
 * (LinkMachineTest, ReconnectScenarioTest). Main thread only, except the volatile snapshots
 * ({@link #phase()}, {@link #inDoubt()}, {@link #down()}, {@link #offline()}) read by the poll.
 *
 * <p>How it is fast:
 * <ul>
 * <li>Race, never guess. A network event, or a live link silent for {@link #SILENT_MS},
 * makes the link {@link Phase#RACING}: input is held back, a spare session dials, and the
 * first proof wins. The old link heard after the doubt began keeps it (the spare is
 * cancelled); the spare reaching the host's list first replaces it at once.</li>
 * <li>Network events never throw progress away: a new event adds a racer (at most
 * {@link #MAX_RACERS}); results of an attempt no longer tracked are ignored by construction.</li>
 * <li>Backoff is {@link LinkLadder}: short at first, never exhausted on screen, restarted by
 * any real network event; with no network at all nothing dials.</li>
 * <li>Leaving the screen parks a live session for {@link #PARK_MS}; coming back within it
 * reuses the session instead of opening another.</li>
 * </ul>
 */
final class LinkMachine {
    /** Most attempts in flight at once. */
    static final int MAX_RACERS = 2;
    /** herdr-core is refreshed every two seconds: two missed refreshes put a live link in doubt. */
    static final long SILENT_MS = 4_000;
    /** A link in doubt for silence is dropped this long after, unless it spoke (6 s in all). */
    static final long SILENCE_DEADLINE_MS = 2_000;
    /** After a network event the old link has one refresh, and a second, to prove itself. */
    static final long NETWORK_DEADLINE_MS = 3_000;
    /** The same for a parked link back on screen. */
    static final long FOREGROUND_DEADLINE_MS = 3_000;
    /** With every network gone, a live link is dropped after this: a handover gap is not an outage. */
    static final long GRACE_MS = 500;
    /** A doubt shorter than this never shows the corner mark, so a blip does not flicker. */
    static final long MARK_MS = 700;
    /** A parked link back on screen dials a spare only if it has not spoken by then. */
    static final long SPARE_MS = 1_000;
    /** How long a live session is kept after the terminal leaves the screen. */
    static final long PARK_MS = 60_000;
    /** A parked link heard this recently (it refreshes every two seconds) is trusted at once. */
    static final long FRESH_MS = 2_500;
    /**
     * Callbacks registered at once report every network the phone already has: within this of
     * coming on screen they are the starting set, not changes.
     */
    static final long BASELINE_MS = 500;

    enum Phase {
        /** Not on screen and no session kept: nothing runs, no callbacks are registered. */
        OFF_SCREEN,
        /** Not on screen, its live session kept (hidden) until {@link #PARK_MS}. */
        PARKED,
        /** Another computer was picked; that switch is the attempt, nothing else dials. */
        SWITCHING,
        /** The session on screen is trusted. */
        LIVE,
        /** The session on screen is in doubt: nothing is sent; its proof races a spare. */
        RACING,
        /** No live session; attempts are in flight. */
        DIALING,
        /** No live session; the next dial waits for {@link Timer#RETRY}. */
        BACKOFF,
        /** No live session and no network: nothing dials until one arrives. */
        NO_NETWORK,
        /** The host is gone from the saved list: only the user goes on. */
        STOPPED
    }

    /** Which callback reported a network: the phone's own, or the default (the VPN when one runs). */
    enum Source { PHYSICAL, DEFAULT }

    /** What began the outage a recovery ends, for the herdr-link timings. */
    enum Trigger { NONE, FOREGROUND, NETWORK, SILENCE, NO_NETWORK, LOST, USER }

    /** One pending timer per kind; a newer arming supersedes the older one. */
    enum Timer { RETRY, GRACE, DEADLINE, SPARE, PARK, MARK }

    enum EventKind {
        FOREGROUND, BACKGROUND, AVAILABLE, LOST, SHAPE, HEARD, LIVE_LOST, ADOPTED, LISTED, FAILED, TIMER,
        USER_RETRY, HOST_CHANGED, HOST_GONE
    }

    enum EffectKind {
        /** Open attempt {@code attempt} to the current host, without attaching; report LISTED or FAILED. */
        DIAL,
        /** Attempt {@code attempt} becomes the session on screen: attach its pane, adopt it, report ADOPTED. */
        LAND,
        /** Close attempt {@code attempt}; whatever it reports later is ignored. */
        CANCEL,
        /** The live session is dead: hold its frame and close it. */
        DROP_LIVE,
        /** Hide the live session and stop polling it; keep it open. */
        PARK,
        /** Show the parked session and poll it again. */
        UNPARK,
        /** Close the parked session. */
        CLOSE_PARKED,
        /** Start {@code timer}: after {@code delayMs} report TIMER with {@code token}. */
        ARM,
        /** Stop {@code timer}. */
        DISARM
    }

    /**
     * What a network looks like, from the fields that mean a different path: validation, the
     * transports and the addresses. Bandwidth and signal strength are never part of it, so their
     * frequent updates never look like a network change.
     */
    static final class NetShape {
        final boolean validated;
        /** A bit per transport (Android's TRANSPORT_ numbers). */
        final int transports;
        /** The network's addresses, sorted and joined; a new address is a new path. */
        final String addresses;

        NetShape(boolean validated, int transports, String addresses) {
            this.validated = validated;
            this.transports = transports;
            this.addresses = addresses == null ? "" : addresses;
        }

        @Override public boolean equals(Object other) {
            if (!(other instanceof NetShape)) return false;
            NetShape that = (NetShape) other;
            return validated == that.validated && transports == that.transports && addresses.equals(that.addresses);
        }

        @Override public int hashCode() {
            return Objects.hash(validated, transports, addresses);
        }

        @Override public String toString() {
            return (validated ? "validated " : "") + Integer.toBinaryString(transports) + " " + addresses;
        }
    }

    static final class Event {
        final EventKind kind;
        final Source source;
        final long net;
        final NetShape shape;
        final long quietMs;
        final boolean busy;
        final boolean live;
        final int attempt;
        final Timer timer;
        final int token;

        private Event(EventKind kind, Source source, long net, NetShape shape, long quietMs, boolean busy,
                boolean live, int attempt, Timer timer, int token) {
            this.kind = kind;
            this.source = source;
            this.net = net;
            this.shape = shape;
            this.quietMs = quietMs;
            this.busy = busy;
            this.live = live;
            this.attempt = attempt;
            this.timer = timer;
            this.token = token;
        }

        private static Event of(EventKind kind) {
            return new Event(kind, null, 0, null, 0, false, false, 0, null, 0);
        }

        /** The terminal is on screen; {@code live}: with a session already open (one handed over). */
        static Event foreground(boolean live) {
            return new Event(EventKind.FOREGROUND, null, 0, null, 0, false, live, 0, null, 0);
        }

        static Event background() { return of(EventKind.BACKGROUND); }

        static Event available(Source source, long net) {
            return new Event(EventKind.AVAILABLE, source, net, null, 0, false, false, 0, null, 0);
        }

        static Event lost(Source source, long net) {
            return new Event(EventKind.LOST, source, net, null, 0, false, false, 0, null, 0);
        }

        static Event shape(Source source, long net, NetShape shape) {
            return new Event(EventKind.SHAPE, source, net, shape, 0, false, false, 0, null, 0);
        }

        /** The poll: the live link last spoke {@code quietMs} ago; {@code busy}: an operation waits on it. */
        static Event heard(long quietMs, boolean busy) {
            return new Event(EventKind.HEARD, null, 0, null, quietMs, busy, false, 0, null, 0);
        }

        /** The session on screen ended by itself (its transport closed, it timed out, Herdr restarted). */
        static Event liveLost() { return of(EventKind.LIVE_LOST); }

        /** A session became the one on screen (a landed attempt, a machine switch). */
        static Event adopted() { return of(EventKind.ADOPTED); }

        static Event listed(int attempt) {
            return new Event(EventKind.LISTED, null, 0, null, 0, false, false, attempt, null, 0);
        }

        static Event failed(int attempt) {
            return new Event(EventKind.FAILED, null, 0, null, 0, false, false, attempt, null, 0);
        }

        static Event timer(Timer timer, int token) {
            return new Event(EventKind.TIMER, null, 0, null, 0, false, false, 0, timer, token);
        }

        /** Reconnect was tapped, or a pane was picked with no link. */
        static Event userRetry() { return of(EventKind.USER_RETRY); }

        /** Another computer was picked: its switch runs instead. */
        static Event hostChanged() { return of(EventKind.HOST_CHANGED); }

        /** The host is no longer saved. */
        static Event hostGone() { return of(EventKind.HOST_GONE); }

        @Override public String toString() {
            switch (kind) {
                case AVAILABLE: case LOST: return kind + "(" + source + " " + net + ")";
                case SHAPE: return kind + "(" + source + " " + net + " " + shape + ")";
                case HEARD: return kind + "(" + quietMs + (busy ? " busy" : "") + ")";
                case LISTED: case FAILED: return kind + "(#" + attempt + ")";
                case TIMER: return kind + "(" + timer + ")";
                case FOREGROUND: return live ? "FOREGROUND(live)" : "FOREGROUND";
                default: return kind.toString();
            }
        }
    }

    static final class Effect {
        final EffectKind kind;
        final int attempt;
        final Timer timer;
        final long delayMs;
        /** Which arming a TIMER answers; not part of equality, so tests name effects plainly. */
        final int token;

        private Effect(EffectKind kind, int attempt, Timer timer, long delayMs, int token) {
            this.kind = kind;
            this.attempt = attempt;
            this.timer = timer;
            this.delayMs = delayMs;
            this.token = token;
        }

        static Effect dial(int attempt) { return new Effect(EffectKind.DIAL, attempt, null, 0, 0); }

        static Effect land(int attempt) { return new Effect(EffectKind.LAND, attempt, null, 0, 0); }

        static Effect cancel(int attempt) { return new Effect(EffectKind.CANCEL, attempt, null, 0, 0); }

        static Effect dropLive() { return new Effect(EffectKind.DROP_LIVE, 0, null, 0, 0); }

        static Effect park() { return new Effect(EffectKind.PARK, 0, null, 0, 0); }

        static Effect unpark() { return new Effect(EffectKind.UNPARK, 0, null, 0, 0); }

        static Effect closeParked() { return new Effect(EffectKind.CLOSE_PARKED, 0, null, 0, 0); }

        static Effect arm(Timer timer, long delayMs) { return new Effect(EffectKind.ARM, 0, timer, delayMs, 0); }

        static Effect disarm(Timer timer) { return new Effect(EffectKind.DISARM, 0, timer, 0, 0); }

        @Override public boolean equals(Object other) {
            if (!(other instanceof Effect)) return false;
            Effect that = (Effect) other;
            return kind == that.kind && attempt == that.attempt && timer == that.timer && delayMs == that.delayMs;
        }

        @Override public int hashCode() {
            return Objects.hash(kind, attempt, timer, delayMs);
        }

        @Override public String toString() {
            switch (kind) {
                case DIAL: case LAND: case CANCEL: return kind + "(#" + attempt + ")";
                case ARM: return kind + "(" + timer + " " + delayMs + ")";
                case DISARM: return kind + "(" + timer + ")";
                default: return kind.toString();
            }
        }
    }

    private final LinkLadder ladder;
    private volatile Phase phase = Phase.OFF_SCREEN;
    /** The physical networks the phone has now. */
    private final Set<Long> physical = new HashSet<>();
    /** A physical network was reported since coming on screen: none left then means none at all. */
    private boolean physicalSeen;
    /** The default network now, 0 for none. */
    private long defaultNet;
    private final Map<Long, NetShape> physicalShapes = new HashMap<>();
    private final Map<Long, NetShape> defaultShapes = new HashMap<>();
    /** Attempts in flight, oldest first, with when each began. */
    private final LinkedHashMap<Integer, Long> attempts = new LinkedHashMap<>();
    /** The attempt being landed, 0 for none. */
    private int landing;
    private int lastAttempt;
    /** While {@link Phase#RACING}: the live link heard after this (uptime ms) is proven. */
    private long proofAfter;
    private long parkedAt;
    /** The network changed (or vanished) while parked: coming back needs fresh proof. */
    private boolean parkedDoubt;
    /** When callbacks started reporting (uptime ms), -1 off screen. */
    private long listenAt = -1;
    private final int[] tokens = new int[Timer.values().length];
    private final boolean[] armed = new boolean[Timer.values().length];
    /** The corner mark may show: a doubt older than {@link #MARK_MS}, or no live link. */
    private volatile boolean marked;
    private volatile boolean noNetwork;
    private Trigger trigger = Trigger.NONE;
    private long outageAt = -1;
    private volatile Trigger lastTrigger = Trigger.NONE;
    private volatile long lastOutageAt = -1;

    LinkMachine(LinkLadder ladder) {
        this.ladder = ladder;
    }

    /** Applies {@code event} at {@code nowMs} (uptime); returns what to do, in order. Main thread. */
    List<Effect> step(Event event, long nowMs) {
        List<Effect> out = new ArrayList<>();
        switch (event.kind) {
            case FOREGROUND: foreground(event.live, nowMs, out); break;
            case BACKGROUND: background(nowMs, out); break;
            case AVAILABLE: available(event.source, event.net, nowMs, out); break;
            case LOST: lost(event.source, event.net, nowMs, out); break;
            case SHAPE: shape(event.source, event.net, event.shape, nowMs, out); break;
            case HEARD: heard(event.quietMs, event.busy, nowMs, out); break;
            case LIVE_LOST: liveLost(nowMs, out); break;
            case ADOPTED: adopted(nowMs, out); break;
            case LISTED: listed(event.attempt, out); break;
            case FAILED: failed(event.attempt, nowMs, out); break;
            case TIMER: timer(event.timer, event.token, nowMs, out); break;
            case USER_RETRY: userRetry(nowMs, out); break;
            case HOST_CHANGED: leave(Phase.SWITCHING, out); break;
            case HOST_GONE: leave(Phase.STOPPED, out); break;
        }
        noNetwork = !network();
        return out;
    }

    Phase phase() { return phase; }

    /** Nothing may be sent over the live link: it is racing for its proof. Any thread. */
    boolean inDoubt() { return phase == Phase.RACING; }

    /** A reconnect is due or running. Any thread. */
    boolean reconnecting() {
        Phase now = phase;
        return now == Phase.RACING || now == Phase.DIALING || now == Phase.BACKOFF || now == Phase.NO_NETWORK;
    }

    /** The corner mark shows the link down (connecting or offline). Any thread. */
    boolean down() { return reconnecting() && marked; }

    /** The phone has no network at all. Any thread. */
    boolean offline() { return noNetwork && phase != Phase.OFF_SCREEN; }

    /** Whether {@code attempt} is still in flight: a result for one that is not is ignored. Main thread. */
    boolean owns(int attempt) { return attempts.containsKey(attempt); }

    /** The attempt being landed, 0 for none. Main thread. */
    int landing() { return landing; }

    /** What began the current outage, {@link Trigger#NONE} while there is none. Main thread. */
    Trigger trigger() { return trigger; }

    /** When the current outage began (uptime ms), -1 for none. Main thread. */
    long outageAt() { return outageAt; }

    /** What began the last outage a session ended. Any thread. */
    Trigger lastTrigger() { return lastTrigger; }

    /** When that outage began (uptime ms), -1 for none. Any thread. */
    long lastOutageAt() { return lastOutageAt; }

    private boolean network() {
        return !(physicalSeen && physical.isEmpty());
    }

    private boolean baseline(long now) {
        return listenAt >= 0 && now - listenAt < BASELINE_MS;
    }

    private void foreground(boolean live, long now, List<Effect> out) {
        if (phase == Phase.OFF_SCREEN) {
            listenAt = now;
            if (live) {
                phase = Phase.LIVE;
                return;
            }
            outage(now, Trigger.FOREGROUND);
            ladder.reset();
            dialOrWait(now, out);
            return;
        }
        if (phase != Phase.PARKED) return;
        disarm(Timer.PARK, out);
        outage(now, Trigger.FOREGROUND);
        if (now - parkedAt >= PARK_MS) {
            out.add(Effect.closeParked());
            ladder.reset();
            dialOrWait(now, out);
            return;
        }
        out.add(Effect.unpark());
        phase = Phase.RACING;
        proofAfter = parkedDoubt ? now : now - FRESH_MS;
        marked = false;
        arm(Timer.MARK, MARK_MS, out);
        if (!network()) {
            arm(Timer.GRACE, GRACE_MS, out);
            return;
        }
        arm(Timer.DEADLINE, FOREGROUND_DEADLINE_MS, out);
        if (parkedDoubt) dial(now, out);
        else arm(Timer.SPARE, SPARE_MS, out);
    }

    private void background(long now, List<Effect> out) {
        if (phase == Phase.OFF_SCREEN || phase == Phase.PARKED) return;
        cancelAll(out);
        disarmAll(out);
        if (phase == Phase.LIVE || phase == Phase.RACING) {
            parkedDoubt = phase == Phase.RACING;
            phase = Phase.PARKED;
            parkedAt = now;
            marked = false;
            arm(Timer.PARK, PARK_MS, out);
            out.add(Effect.park());
            return;
        }
        off();
    }

    private void available(Source source, long net, long now, List<Effect> out) {
        if (phase == Phase.OFF_SCREEN) return;
        if (source == Source.PHYSICAL) {
            physicalSeen = true;
            if (!physical.add(net)) return;
        } else {
            if (net == defaultNet) return;
            defaultNet = net;
        }
        if (baseline(now)) return;
        networkEvent(now, out);
    }

    private void lost(Source source, long net, long now, List<Effect> out) {
        if (phase == Phase.OFF_SCREEN) return;
        if (source == Source.PHYSICAL) {
            if (!physical.remove(net)) return;
            physicalShapes.remove(net);
            if (physical.isEmpty()) {
                networkGone(now, out);
                return;
            }
        } else {
            if (net != defaultNet) return;
            defaultNet = 0;
            defaultShapes.remove(net);
        }
        networkEvent(now, out);
    }

    private void shape(Source source, long net, NetShape shape, long now, List<Effect> out) {
        if (phase == Phase.OFF_SCREEN || shape == null) return;
        boolean known = source == Source.PHYSICAL ? physical.contains(net) : net == defaultNet;
        if (!known) return;
        NetShape before = (source == Source.PHYSICAL ? physicalShapes : defaultShapes).put(net, shape);
        // The first shape of a network is its starting point; only a change is an event.
        if (before == null || before.equals(shape) || baseline(now)) return;
        networkEvent(now, out);
    }

    /** A real network change, with a network present. */
    private void networkEvent(long now, List<Effect> out) {
        ladder.reset();
        switch (phase) {
            case PARKED:
                parkedDoubt = true;
                return;
            case LIVE:
                race(now, Trigger.NETWORK, NETWORK_DEADLINE_MS, out);
                dial(now, out);
                return;
            case RACING:
                disarm(Timer.GRACE, out);
                disarm(Timer.SPARE, out);
                proofAfter = now;
                arm(Timer.DEADLINE, NETWORK_DEADLINE_MS, out);
                dial(now, out);
                return;
            case DIALING:
                dial(now, out);
                return;
            case BACKOFF:
            case NO_NETWORK:
                disarm(Timer.RETRY, out);
                dial(now, out);
                phase = Phase.DIALING;
                marked = true;
                return;
            default:
        }
    }

    /** The last physical network is gone. */
    private void networkGone(long now, List<Effect> out) {
        switch (phase) {
            case PARKED:
                parkedDoubt = true;
                return;
            case LIVE:
                phase = Phase.RACING;
                proofAfter = now;
                outage(now, Trigger.NO_NETWORK);
                marked = false;
                arm(Timer.MARK, MARK_MS, out);
                arm(Timer.GRACE, GRACE_MS, out);
                return;
            case RACING:
                cancelAll(out);
                disarm(Timer.DEADLINE, out);
                disarm(Timer.SPARE, out);
                arm(Timer.GRACE, GRACE_MS, out);
                return;
            case DIALING:
            case BACKOFF:
                cancelAll(out);
                disarm(Timer.RETRY, out);
                phase = Phase.NO_NETWORK;
                marked = true;
                return;
            default:
        }
    }

    private void heard(long quietMs, boolean busy, long now, List<Effect> out) {
        if (phase == Phase.LIVE) {
            if (busy || quietMs < SILENT_MS) return;
            race(now, Trigger.SILENCE, SILENCE_DEADLINE_MS, out);
            dial(now, out);
            return;
        }
        if (phase == Phase.RACING && now - quietMs > proofAfter) live(out);
    }

    private void liveLost(long now, List<Effect> out) {
        switch (phase) {
            case LIVE:
            case RACING:
            case SWITCHING:
                outage(now, Trigger.LOST);
                disarm(Timer.DEADLINE, out);
                disarm(Timer.SPARE, out);
                disarm(Timer.GRACE, out);
                disarm(Timer.MARK, out);
                marked = true;
                if (!network()) {
                    cancelAll(out);
                    disarm(Timer.RETRY, out);
                    phase = Phase.NO_NETWORK;
                    return;
                }
                phase = Phase.DIALING;
                // A racing spare carries on; otherwise a dial now.
                if (attempts.isEmpty()) {
                    disarm(Timer.RETRY, out);
                    ladder.reset();
                    dial(now, out);
                }
                return;
            case PARKED:
                disarmAll(out);
                off();
                return;
            default:
        }
    }

    private void adopted(long now, List<Effect> out) {
        if (phase == Phase.OFF_SCREEN || phase == Phase.PARKED) {
            // A switch that finished off screen: its session is kept like one parked here.
            if (phase == Phase.OFF_SCREEN) {
                phase = Phase.PARKED;
                parkedAt = now;
                parkedDoubt = false;
                arm(Timer.PARK, PARK_MS, out);
            }
            out.add(Effect.park());
            return;
        }
        live(out);
    }

    private void listed(int attempt, List<Effect> out) {
        boolean racing = phase == Phase.RACING;
        if (!attempts.containsKey(attempt) || landing != 0 || !racing && phase != Phase.DIALING) {
            attempts.remove(attempt);
            out.add(Effect.cancel(attempt));
            return;
        }
        for (Iterator<Integer> others = attempts.keySet().iterator(); others.hasNext(); ) {
            int other = others.next();
            if (other == attempt) continue;
            others.remove();
            out.add(Effect.cancel(other));
        }
        landing = attempt;
        if (racing) {
            // The spare reached the host before the old link proved itself: the old one is dead.
            out.add(Effect.dropLive());
            disarm(Timer.DEADLINE, out);
            disarm(Timer.GRACE, out);
            disarm(Timer.SPARE, out);
        }
        // The mark keeps its own time: a doubt that ends in a quick landing never shows it.
        phase = Phase.DIALING;
        out.add(Effect.land(attempt));
    }

    private void failed(int attempt, long now, List<Effect> out) {
        if (attempts.remove(attempt) == null) return;
        if (attempt == landing) landing = 0;
        if (!attempts.isEmpty()) return;
        if (phase == Phase.RACING) {
            if (!network()) return;
            long delay = ladder.next(now);
            if (delay == 0) dial(now, out);
            else arm(Timer.SPARE, delay, out);
            return;
        }
        if (phase == Phase.DIALING) retryLater(now, out);
    }

    private void timer(Timer timer, int token, long now, List<Effect> out) {
        int i = timer.ordinal();
        if (!armed[i] || tokens[i] != token) return;
        armed[i] = false;
        switch (timer) {
            case RETRY:
                if (phase != Phase.BACKOFF) return;
                if (network()) {
                    dial(now, out);
                    phase = Phase.DIALING;
                } else {
                    phase = Phase.NO_NETWORK;
                }
                return;
            case SPARE:
                if (phase == Phase.RACING && network()) dial(now, out);
                return;
            case GRACE:
                if (phase != Phase.RACING || network()) return;
                out.add(Effect.dropLive());
                cancelAll(out);
                disarm(Timer.DEADLINE, out);
                disarm(Timer.SPARE, out);
                disarm(Timer.MARK, out);
                phase = Phase.NO_NETWORK;
                marked = true;
                return;
            case DEADLINE:
                if (phase != Phase.RACING) return;
                out.add(Effect.dropLive());
                disarm(Timer.SPARE, out);
                disarm(Timer.MARK, out);
                marked = true;
                if (attempts.isEmpty()) retryLater(now, out);
                else phase = Phase.DIALING;
                return;
            case PARK:
                if (phase != Phase.PARKED) return;
                out.add(Effect.closeParked());
                off();
                return;
            case MARK:
                marked = true;
                return;
            default:
        }
    }

    private void userRetry(long now, List<Effect> out) {
        switch (phase) {
            case BACKOFF:
            case STOPPED:
                outage(now, Trigger.USER);
                disarm(Timer.RETRY, out);
                ladder.reset();
                dialOrWait(now, out);
                return;
            case RACING:
                if (attempts.isEmpty() && network()) {
                    disarm(Timer.SPARE, out);
                    dial(now, out);
                }
                return;
            default:
        }
    }

    /** A switch to another computer, or its host gone: nothing of this link goes on. */
    private void leave(Phase next, List<Effect> out) {
        if (phase == Phase.OFF_SCREEN || phase == Phase.PARKED) return;
        cancelAll(out);
        disarmAll(out);
        phase = next;
        marked = false;
        outageAt = -1;
        trigger = Trigger.NONE;
    }

    private void race(long now, Trigger cause, long deadlineMs, List<Effect> out) {
        phase = Phase.RACING;
        proofAfter = now;
        outage(now, cause);
        marked = false;
        arm(Timer.MARK, MARK_MS, out);
        arm(Timer.DEADLINE, deadlineMs, out);
    }

    private void live(List<Effect> out) {
        cancelAll(out);
        disarmAll(out);
        ladder.reset();
        phase = Phase.LIVE;
        marked = false;
        if (outageAt >= 0) {
            lastTrigger = trigger;
            lastOutageAt = outageAt;
        }
        outageAt = -1;
        trigger = Trigger.NONE;
    }

    /** Dials now, or waits for a network when there is none. */
    private void dialOrWait(long now, List<Effect> out) {
        marked = true;
        if (!network()) {
            phase = Phase.NO_NETWORK;
            return;
        }
        dial(now, out);
        phase = Phase.DIALING;
    }

    private void retryLater(long now, List<Effect> out) {
        marked = true;
        if (!network()) {
            phase = Phase.NO_NETWORK;
            return;
        }
        long delay = ladder.next(now);
        if (delay == 0) {
            dial(now, out);
            phase = Phase.DIALING;
        } else {
            arm(Timer.RETRY, delay, out);
            phase = Phase.BACKOFF;
        }
    }

    /** Adds an attempt, making room by cancelling the oldest one not landing. */
    private void dial(long now, List<Effect> out) {
        if (!network()) return;
        if (attempts.size() >= MAX_RACERS) {
            Integer oldest = null;
            for (int id : attempts.keySet()) {
                if (id != landing) {
                    oldest = id;
                    break;
                }
            }
            if (oldest == null) return;
            attempts.remove(oldest);
            out.add(Effect.cancel(oldest));
        }
        // A dial outside the ladder is its step 0: the first retry after it waits the second step.
        if (ladder.steps() == 0) ladder.next(now);
        int attempt = ++lastAttempt;
        attempts.put(attempt, now);
        out.add(Effect.dial(attempt));
    }

    private void cancelAll(List<Effect> out) {
        for (int attempt : attempts.keySet()) out.add(Effect.cancel(attempt));
        attempts.clear();
        landing = 0;
    }

    private void arm(Timer timer, long delayMs, List<Effect> out) {
        int i = timer.ordinal();
        tokens[i]++;
        armed[i] = true;
        out.add(new Effect(EffectKind.ARM, 0, timer, delayMs, tokens[i]));
    }

    private void disarm(Timer timer, List<Effect> out) {
        int i = timer.ordinal();
        if (!armed[i]) return;
        armed[i] = false;
        tokens[i]++;
        out.add(Effect.disarm(timer));
    }

    private void disarmAll(List<Effect> out) {
        for (Timer timer : Timer.values()) disarm(timer, out);
    }

    private void outage(long now, Trigger cause) {
        if (outageAt >= 0) return;
        outageAt = now;
        trigger = cause;
    }

    /** Off screen: the callbacks are unregistered, so what they said is forgotten. */
    private void off() {
        phase = Phase.OFF_SCREEN;
        physical.clear();
        physicalSeen = false;
        defaultNet = 0;
        physicalShapes.clear();
        defaultShapes.clear();
        marked = false;
        outageAt = -1;
        trigger = Trigger.NONE;
        listenAt = -1;
        parkedDoubt = false;
    }
}
