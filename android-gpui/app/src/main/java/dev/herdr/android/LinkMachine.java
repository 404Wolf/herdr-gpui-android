package dev.herdr.android;

import java.util.ArrayList;
import java.util.Collection;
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
 * (LinkMachineTest, ReconnectScenarioTest). Main thread only, except {@link #inputAllowed} and
 * {@link #status()}, which any thread reads.
 *
 * <p>The machine owns the session on screen: {@link #owner()} is its native handle, set when a
 * session is adopted and cleared the moment the machine decides it is gone. Events about a
 * session name its handle, and one about any other handle changes nothing, so a late report
 * from a session already dropped, parked or replaced can never act on the one on screen.
 *
 * <p>How it is fast:
 * <ul>
 * <li>Race, never guess. A network event, a live link silent for {@link #SILENT_MS}, or a
 * parked link back on screen makes the link {@link Phase#RACING}: input is held back (each
 * session's own gate closes too, read by its session thread at every write), the old session is
 * probed (its own ping, begun after the doubt and answered beside any slow call), and a spare
 * session dials. The probe answered first keeps the old session; the spare reaching the host's
 * list first replaces it. A probe counts only if sent over a network the phone still has: the
 * last network going voids it.</li>
 * <li>Dials run in parallel to the {@link LinkLadder}: the next one starts a ladder step after
 * the last one began, not after it failed, so a dial lost in a dead path never holds up the
 * one that finds the signal back. At most {@link #MAX_RACERS} are in flight; each has its own
 * deadline, after which it gives its slot up.</li>
 * <li>Connectivity is total: the networks on screen are seeded when the terminal comes on
 * screen, and every callback is one transition (gone, back, or changed), so a network that
 * returns always dials, and with none nothing does.</li>
 * <li>Leaving the screen parks a live session for {@link #PARK_MS} (elapsed real time, which
 * counts deep sleep); coming back within it probes the session instead of opening another.</li>
 * </ul>
 */
final class LinkMachine {
    /** Most attempts in flight at once. */
    static final int MAX_RACERS = 2;
    /**
     * A session on screen pings its core every second, beside any slow call (core_session's
     * Ping): two missed pings put a live link in doubt, busy or not.
     */
    static final long SILENT_MS = 2_000;
    /** A link in doubt for silence is dropped this long after, unless its probe came back (4 s in all). */
    static final long SILENCE_DEADLINE_MS = 2_000;
    /** After a network event the old link has this long to answer its probe. */
    static final long NETWORK_DEADLINE_MS = 3_000;
    /** The same for a parked link back on screen. */
    static final long FOREGROUND_DEADLINE_MS = 3_000;
    /** With every network gone, a live link is dropped after this: a handover gap is not an outage. */
    static final long GRACE_MS = 500;
    /** A doubt shorter than this never shows the corner mark, so a blip does not flicker. */
    static final long MARK_MS = 700;
    /** A parked link back on screen dials a spare only if its probe has not come back by then. */
    static final long SPARE_MS = 1_000;
    /** How long a live session is kept after the terminal leaves the screen. */
    static final long PARK_MS = 60_000;
    /**
     * Callbacks registered at once report every network the phone already has: within this of
     * coming on screen a changed shape is the starting point, not a change. A network arriving
     * or the last one leaving is never discounted.
     */
    static final long BASELINE_MS = 500;
    /** The shortest time a dial has to reach the host's list before it gives up its slot. */
    static final long DIAL_DEADLINE_MS = 2_000;
    /** A dial that reached the list has this long to attach its pane and be adopted. */
    static final long LANDING_DEADLINE_MS = 4_000;
    /** {@link #awaited} while no probe can settle the race: none was sent over a network present now. */
    private static final long NO_PROOF = Long.MAX_VALUE;

    enum Phase {
        /** Not on screen and no session kept: nothing runs, no callbacks are registered. */
        OFF_SCREEN,
        /** Not on screen, its live session kept (hidden) until {@link #PARK_MS}. */
        PARKED,
        /** Another computer was picked; that switch is the attempt, nothing else dials. */
        SWITCHING,
        /** The session on screen is trusted: the only phase that takes input. */
        LIVE,
        /** The session on screen is in doubt: nothing is sent; its probe races a spare. */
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

    /** What began the outage a recovery ends, for the herdr-link timings and the badge. */
    enum Trigger { NONE, FOREGROUND, NETWORK, SILENCE, NO_NETWORK, LOST, USER }

    /**
     * One pending timer per kind; a newer arming supersedes the older one. {@code RETRY} is the
     * next dial of the ladder; {@code STALL} the earliest deadline of an attempt in flight.
     */
    enum Timer { RETRY, STALL, GRACE, DEADLINE, SPARE, PARK, MARK }

    enum EventKind {
        FOREGROUND, BACKGROUND, AVAILABLE, LOST, SHAPE, NETWORKS, HEARD, PROVED, LIVE_LOST, ADOPTED,
        NO_SESSION, LISTED, FAILED, TIMER, USER_RETRY, HOST_CHANGED, HOST_GONE
    }

    enum EffectKind {
        /** Open attempt {@code attempt} to the current host, without attaching; report LISTED or FAILED. */
        DIAL,
        /** Attempt {@code attempt} becomes the session on screen: attach its pane, adopt it, report ADOPTED. */
        LAND,
        /** Close attempt {@code attempt}; whatever it reports later is ignored. */
        CANCEL,
        /** Session {@code handle} is dead: hold its frame and close it. */
        DROP_LIVE,
        /** Hide session {@code handle} and stop polling it; keep it open. */
        PARK,
        /** Show parked session {@code handle} and poll it again. */
        UNPARK,
        /** Close parked session {@code handle}. */
        CLOSE_PARKED,
        /** Ask session {@code handle} for proof {@code probe}; report PROVED. */
        PROBE,
        /**
         * Tell every session the phone's path changed: an Iroh one moves its endpoint to the new
         * path (Android tells Java alone of network changes). Before any probe that follows.
         */
        NETWORK_CHANGED,
        /**
         * Session {@code handle} takes input: it is the live session on screen. The session
         * thread reads this at each write (RemoteNative.setInputAllowed).
         */
        OPEN_INPUT,
        /** Session {@code handle} takes no more input, whatever was queued for it: always first. */
        CLOSE_INPUT,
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

        /** For logcat: never the addresses themselves. */
        @Override public String toString() {
            return (validated ? "validated " : "") + Integer.toBinaryString(transports);
        }
    }

    static final class Event {
        final EventKind kind;
        final Source source;
        final long net;
        final NetShape shape;
        /** The session the event is about (HEARD, PROVED, LIVE_LOST, ADOPTED), 0 for none. */
        final long handle;
        final long quietMs;
        /** PROVED: the newest probe answered. */
        final long probe;
        final int attempt;
        final Timer timer;
        final int token;
        /** FOREGROUND, NETWORKS: the physical networks the phone has now. */
        final Set<Long> networks;

        private Event(EventKind kind, Source source, long net, NetShape shape, long handle, long quietMs,
                long probe, int attempt, Timer timer, int token, Set<Long> networks) {
            this.kind = kind;
            this.source = source;
            this.net = net;
            this.shape = shape;
            this.handle = handle;
            this.quietMs = quietMs;
            this.probe = probe;
            this.attempt = attempt;
            this.timer = timer;
            this.token = token;
            this.networks = networks;
        }

        private static Event of(EventKind kind) {
            return new Event(kind, null, 0, null, 0, 0, 0, 0, null, 0, null);
        }

        private static Event about(EventKind kind, long handle) {
            return new Event(kind, null, 0, null, handle, 0, 0, 0, null, 0, null);
        }

        /**
         * The terminal is on screen, and the phone has these physical networks now.
         * {@code handedOver}: the session Home opened for it and handed over, 0 for none.
         */
        static Event foreground(long handedOver, Collection<Long> networks) {
            return new Event(EventKind.FOREGROUND, null, 0, null, handedOver, 0, 0, 0, null, 0,
                    new HashSet<>(networks));
        }

        static Event background() { return of(EventKind.BACKGROUND); }

        static Event available(Source source, long net) {
            return new Event(EventKind.AVAILABLE, source, net, null, 0, 0, 0, 0, null, 0, null);
        }

        static Event lost(Source source, long net) {
            return new Event(EventKind.LOST, source, net, null, 0, 0, 0, 0, null, 0, null);
        }

        static Event shape(Source source, long net, NetShape shape) {
            return new Event(EventKind.SHAPE, source, net, shape, 0, 0, 0, 0, null, 0, null);
        }

        /**
         * The physical callback was registered after a refusal: these are the physical networks
         * the phone has now. One lost meanwhile had no callback to say so; one new is reported
         * by its own callback too.
         */
        static Event networks(Collection<Long> networks) {
            return new Event(EventKind.NETWORKS, Source.PHYSICAL, 0, null, 0, 0, 0, 0, null, 0,
                    new HashSet<>(networks));
        }

        /** The poll: session {@code handle} last spoke {@code quietMs} ago. */
        static Event heard(long handle, long quietMs) {
            return new Event(EventKind.HEARD, null, 0, null, handle, quietMs, 0, 0, null, 0, null);
        }

        /** The poll: session {@code handle} answered every probe up to {@code probe}. */
        static Event proved(long handle, long probe) {
            return new Event(EventKind.PROVED, null, 0, null, handle, 0, probe, 0, null, 0, null);
        }

        /** Session {@code handle} ended by itself (its transport closed, it timed out, Herdr restarted). */
        static Event liveLost(long handle) { return about(EventKind.LIVE_LOST, handle); }

        /** Session {@code handle} became the one on screen (a landed attempt, a machine switch, Home's). */
        static Event adopted(long handle) { return about(EventKind.ADOPTED, handle); }

        /** A switch ended with no session (offline, or refused after closing it): dial the host shown. */
        static Event noSession() { return of(EventKind.NO_SESSION); }

        static Event listed(int attempt) {
            return new Event(EventKind.LISTED, null, 0, null, 0, 0, 0, attempt, null, 0, null);
        }

        static Event failed(int attempt) {
            return new Event(EventKind.FAILED, null, 0, null, 0, 0, 0, attempt, null, 0, null);
        }

        static Event timer(Timer timer, int token) {
            return new Event(EventKind.TIMER, null, 0, null, 0, 0, 0, 0, timer, token, null);
        }

        /** Reconnect was tapped, or a pane was picked with no link. */
        static Event userRetry() { return of(EventKind.USER_RETRY); }

        /** Another computer was picked: its switch runs instead. */
        static Event hostChanged() { return of(EventKind.HOST_CHANGED); }

        /** The host is no longer saved. */
        static Event hostGone() { return of(EventKind.HOST_GONE); }

        @Override public String toString() {
            switch (kind) {
                case FOREGROUND: return kind + "(" + (handle > 0 ? "@" + handle + " " : "") + networks.size() + " networks)";
                case NETWORKS: return kind + "(" + networks.size() + ")";
                case AVAILABLE: case LOST: return kind + "(" + source + " " + net + ")";
                case SHAPE: return kind + "(" + source + " " + net + " " + shape + ")";
                case HEARD: return kind + "(@" + handle + " " + quietMs + ")";
                case PROVED: return kind + "(@" + handle + " " + probe + ")";
                case LIVE_LOST: case ADOPTED: return kind + "(@" + handle + ")";
                case LISTED: case FAILED: return kind + "(#" + attempt + ")";
                case TIMER: return kind + "(" + timer + ")";
                default: return kind.toString();
            }
        }
    }

    static final class Effect {
        final EffectKind kind;
        final int attempt;
        /** DROP_LIVE, PARK, UNPARK, CLOSE_PARKED, PROBE, OPEN_INPUT, CLOSE_INPUT: the session. */
        final long handle;
        final long probe;
        final Timer timer;
        final long delayMs;
        /** Which arming a TIMER answers; not part of equality, so tests name effects plainly. */
        final int token;

        private Effect(EffectKind kind, int attempt, long handle, long probe, Timer timer, long delayMs, int token) {
            this.kind = kind;
            this.attempt = attempt;
            this.handle = handle;
            this.probe = probe;
            this.timer = timer;
            this.delayMs = delayMs;
            this.token = token;
        }

        static Effect dial(int attempt) { return new Effect(EffectKind.DIAL, attempt, 0, 0, null, 0, 0); }

        static Effect land(int attempt) { return new Effect(EffectKind.LAND, attempt, 0, 0, null, 0, 0); }

        static Effect cancel(int attempt) { return new Effect(EffectKind.CANCEL, attempt, 0, 0, null, 0, 0); }

        static Effect dropLive(long handle) { return new Effect(EffectKind.DROP_LIVE, 0, handle, 0, null, 0, 0); }

        static Effect park(long handle) { return new Effect(EffectKind.PARK, 0, handle, 0, null, 0, 0); }

        static Effect unpark(long handle) { return new Effect(EffectKind.UNPARK, 0, handle, 0, null, 0, 0); }

        static Effect closeParked(long handle) { return new Effect(EffectKind.CLOSE_PARKED, 0, handle, 0, null, 0, 0); }

        static Effect probe(long handle, long probe) { return new Effect(EffectKind.PROBE, 0, handle, probe, null, 0, 0); }

        static Effect networkChanged() { return new Effect(EffectKind.NETWORK_CHANGED, 0, 0, 0, null, 0, 0); }

        static Effect openInput(long handle) { return new Effect(EffectKind.OPEN_INPUT, 0, handle, 0, null, 0, 0); }

        static Effect closeInput(long handle) { return new Effect(EffectKind.CLOSE_INPUT, 0, handle, 0, null, 0, 0); }

        static Effect arm(Timer timer, long delayMs) { return new Effect(EffectKind.ARM, 0, 0, 0, timer, delayMs, 0); }

        static Effect disarm(Timer timer) { return new Effect(EffectKind.DISARM, 0, 0, 0, timer, 0, 0); }

        @Override public boolean equals(Object other) {
            if (!(other instanceof Effect)) return false;
            Effect that = (Effect) other;
            return kind == that.kind && attempt == that.attempt && handle == that.handle && probe == that.probe
                    && timer == that.timer && delayMs == that.delayMs;
        }

        @Override public int hashCode() {
            return Objects.hash(kind, attempt, handle, probe, timer, delayMs);
        }

        @Override public String toString() {
            switch (kind) {
                case DIAL: case LAND: case CANCEL: return kind + "(#" + attempt + ")";
                case DROP_LIVE: case PARK: case UNPARK: case CLOSE_PARKED: case OPEN_INPUT: case CLOSE_INPUT:
                    return kind + "(@" + handle + ")";
                case PROBE: return kind + "(@" + handle + " " + probe + ")";
                case ARM: return kind + "(" + timer + " " + delayMs + ")";
                case DISARM: return kind + "(" + timer + ")";
                default: return kind.toString();
            }
        }
    }

    /** What the badge shows, from one read: any thread. */
    static final class Status {
        final Phase phase;
        /** The corner mark shows the link down: a doubt older than {@link #MARK_MS}, or no live session. */
        final boolean marked;
        /** What began the outage, {@link Trigger#NONE} for none. */
        final Trigger trigger;
        /** When the outage began (the machine's clock), -1 for none. */
        final long outageAt;

        Status(Phase phase, boolean marked, Trigger trigger, long outageAt) {
            this.phase = phase;
            this.marked = marked;
            this.trigger = trigger;
            this.outageAt = outageAt;
        }

        /** A reconnect is due or running. */
        boolean reconnecting() {
            return phase == Phase.RACING || phase == Phase.DIALING || phase == Phase.BACKOFF
                    || phase == Phase.NO_NETWORK;
        }

        /** The corner mark shows the link down (connecting, or no network). */
        boolean down() { return reconnecting() && marked; }

        /** No network at all: nothing dials. */
        boolean offline() { return phase == Phase.NO_NETWORK; }
    }

    private final LinkLadder ladder;
    private Phase phase = Phase.OFF_SCREEN;
    /** The session on screen or parked, 0 for none: set only in LIVE, RACING and PARKED. */
    private long owner;
    /** The physical networks the phone has now: seeded on screen, then kept by the callbacks. */
    private final Set<Long> physical = new HashSet<>();
    /** The default network now, 0 for none. */
    private long defaultNet;
    private final Map<Long, NetShape> physicalShapes = new HashMap<>();
    private NetShape defaultShape;
    /** Attempts in flight, oldest first, each with its deadline. */
    private final LinkedHashMap<Integer, Long> attempts = new LinkedHashMap<>();
    /** The attempt being landed, 0 for none; its deadline is {@link #LANDING_DEADLINE_MS}. */
    private int landing;
    private int lastAttempt;
    /** The ladder's next dial is due, waiting for a free slot. */
    private boolean dialDue;
    /** Probes asked so far; {@link #awaited} is the one that settles the race now running. */
    private long probes;
    private long awaited;
    private long parkedAt;
    /** When {@link Timer#STALL} fires: the earliest deadline in flight. */
    private long stallAt;
    /** The network changed (or vanished) while parked: coming back dials a spare at once. */
    private boolean parkedDoubt;
    /** When the terminal came on screen (the machine's clock), -1 off screen. */
    private long listenAt = -1;
    private final int[] tokens = new int[Timer.values().length];
    private final boolean[] armed = new boolean[Timer.values().length];
    private boolean marked;
    private Trigger trigger = Trigger.NONE;
    private long outageAt = -1;
    private Trigger lastTrigger = Trigger.NONE;
    private long lastOutageAt = -1;
    /** The handle input may go to, 0 for none: {@link #owner} while LIVE. */
    private volatile long inputHandle;
    /**
     * The sessions whose own input gate (read by their session thread at each write) may be
     * open: a session starts open, so every one the machine takes is here until it closes it.
     */
    private final Set<Long> gates = new HashSet<>();
    private volatile Status status = new Status(Phase.OFF_SCREEN, false, Trigger.NONE, -1);

    LinkMachine(LinkLadder ladder) {
        this.ladder = ladder;
    }

    /**
     * Applies {@code event} at {@code nowMs} (elapsed real time: it counts deep sleep); returns
     * what to do, in order. Main thread.
     */
    List<Effect> step(Event event, long nowMs) {
        List<Effect> out = new ArrayList<>();
        switch (event.kind) {
            case FOREGROUND: foreground(event.handle, event.networks, nowMs, out); break;
            case BACKGROUND: background(nowMs, out); break;
            case AVAILABLE: case LOST: case SHAPE: network(event, nowMs, out); break;
            case NETWORKS: reconcile(event.networks, nowMs, out); break;
            case HEARD: heard(event.handle, event.quietMs, nowMs, out); break;
            case PROVED: proved(event.handle, event.probe, out); break;
            case LIVE_LOST: liveLost(event.handle, nowMs, out); break;
            case ADOPTED: adopted(event.handle, nowMs, out); break;
            case NO_SESSION: noSession(nowMs, out); break;
            case LISTED: listed(event.attempt, nowMs, out); break;
            case FAILED: failed(event.attempt, nowMs, out); break;
            case TIMER: timer(event.timer, event.token, nowMs, out); break;
            case USER_RETRY: userRetry(nowMs, out); break;
            case HOST_CHANGED: leave(Phase.SWITCHING, out); break;
            case HOST_GONE: leave(Phase.STOPPED, out); break;
        }
        long open = phase == Phase.LIVE ? owner : 0;
        long was = inputHandle;
        inputHandle = open;
        // Each session's own gate follows: closed before anything else is done about it, opened
        // once all else is.
        int first = 0;
        for (Iterator<Long> all = gates.iterator(); all.hasNext(); ) {
            long handle = all.next();
            if (handle == open) continue;
            all.remove();
            out.add(first++, Effect.closeInput(handle));
        }
        if (open != 0 && (gates.add(open) || open != was)) out.add(Effect.openInput(open));
        status = new Status(phase, marked, trigger, outageAt);
        return out;
    }

    /** Whether input may go to session {@code handle} now: it is the live session on screen. Any thread. */
    boolean inputAllowed(long handle) {
        return handle != 0 && handle == inputHandle;
    }

    /** The link as the badge shows it. Any thread. */
    Status status() { return status; }

    Phase phase() { return phase; }

    /** The session on screen or parked, 0 for none. Main thread. */
    long owner() { return owner; }

    /** Whether {@code attempt} is still in flight: a result for one that is not is ignored. Main thread. */
    boolean owns(int attempt) { return attempts.containsKey(attempt); }

    /** The attempt being landed, 0 for none. Main thread. */
    int landing() { return landing; }

    /** Whether {@code timer} is pending. Main thread. */
    boolean armed(Timer timer) { return armed[timer.ordinal()]; }

    /** Attempts in flight. Main thread. */
    int attempts() { return attempts.size(); }

    /** Whether the phone has a network. Main thread. */
    boolean network() { return !physical.isEmpty(); }

    /** What began the current outage, {@link Trigger#NONE} while there is none. Main thread. */
    Trigger trigger() { return trigger; }

    /** When the current outage began, -1 for none. Main thread. */
    long outageAt() { return outageAt; }

    /** What began the last outage a session ended. Main thread. */
    Trigger lastTrigger() { return lastTrigger; }

    /** When that outage began, -1 for none. Main thread. */
    long lastOutageAt() { return lastOutageAt; }

    /**
     * What must always hold between events, null when it does: one owner, never both a live
     * session and one landing; never stuck, with nothing pending that will move the phase on;
     * nothing in flight with no network. LinkMachineTest checks it after every event.
     */
    String broken() {
        boolean owned = phase == Phase.LIVE || phase == Phase.RACING || phase == Phase.PARKED;
        if (owned != (owner != 0)) return "owner " + owner + " in " + phase;
        if (phase == Phase.LIVE && !network()) return "live with no network";
        if (landing != 0 && !attempts.containsKey(landing)) return "landing #" + landing + " not in flight";
        if (landing != 0 && owner != 0) return "a session on screen while #" + landing + " lands";
        if (attempts.size() > MAX_RACERS) return attempts.size() + " attempts";
        if (!network() && !attempts.isEmpty() && phase != Phase.PARKED) return "attempts with no network";
        boolean dialing = armed(Timer.RETRY) || dialDue || landing != 0;
        boolean bounded = attempts.isEmpty() || armed(Timer.STALL);
        switch (phase) {
            case PARKED:
                return armed(Timer.PARK) ? null : "parked with no expiry";
            case RACING:
                if (!armed(Timer.DEADLINE) && !armed(Timer.GRACE)) return "racing with no deadline";
                return bounded ? null : "racing attempts with no deadline";
            case DIALING:
                if (attempts.isEmpty()) return "dialing nothing";
                if (!bounded) return "dialing with no deadline";
                return dialing ? null : "dialing with no next dial";
            case BACKOFF:
                return armed(Timer.RETRY) && attempts.isEmpty() ? null : "backoff with no retry";
            case NO_NETWORK:
                return network() ? "no network with a network" : null;
            case OFF_SCREEN:
            case SWITCHING:
            case STOPPED:
                return attempts.isEmpty() ? null : attempts.size() + " attempts in " + phase;
            default:
                return null;
        }
    }

    private boolean baseline(long now) {
        return listenAt >= 0 && now - listenAt < BASELINE_MS;
    }

    private void foreground(long handedOver, Set<Long> networks, long now, List<Effect> out) {
        if (phase != Phase.OFF_SCREEN && phase != Phase.PARKED) return;
        boolean changed = !physical.equals(networks);
        physical.clear();
        physical.addAll(networks);
        physicalShapes.keySet().retainAll(physical);
        listenAt = now;
        if (phase == Phase.OFF_SCREEN) {
            if (handedOver > 0) {
                owner = handedOver;
                gates.add(handedOver);
                // Home's session, just opened: trusted as it is, unless there is no network now.
                if (network()) phase = Phase.LIVE;
                else race(now, Trigger.NO_NETWORK, Timer.GRACE, GRACE_MS, out);
                return;
            }
            outage(now, Trigger.FOREGROUND);
            ladder.reset();
            dialOrWait(now, out);
            return;
        }
        disarm(Timer.PARK, out);
        outage(now, Trigger.FOREGROUND);
        if (now - parkedAt >= PARK_MS) {
            out.add(Effect.closeParked(owner));
            owner = 0;
            ladder.reset();
            dialOrWait(now, out);
            return;
        }
        // Networks that came and went off screen were never told to the parked session.
        if (changed && network()) out.add(Effect.networkChanged());
        // Back on screen after any gap, the session proves itself before it takes input.
        out.add(Effect.unpark(owner));
        if (!network()) {
            race(now, Trigger.FOREGROUND, Timer.GRACE, GRACE_MS, out);
            return;
        }
        race(now, Trigger.FOREGROUND, Timer.DEADLINE, FOREGROUND_DEADLINE_MS, out);
        if (parkedDoubt || changed) dial(now, true, out);
        else arm(Timer.SPARE, SPARE_MS, out);
    }

    private void background(long now, List<Effect> out) {
        if (phase == Phase.OFF_SCREEN || phase == Phase.PARKED) return;
        cancelAll(out);
        disarmAll(out);
        if (owner != 0) {
            parkedDoubt = phase == Phase.RACING;
            phase = Phase.PARKED;
            parkedAt = now;
            marked = false;
            arm(Timer.PARK, PARK_MS, out);
            out.add(Effect.park(owner));
            return;
        }
        off();
    }

    /** A network callback, as one transition: the last network gone, one back, or a path changed. */
    private void network(Event event, long now, List<Effect> out) {
        if (phase == Phase.OFF_SCREEN) return;
        boolean before = network();
        boolean changed = false;
        switch (event.kind) {
            case AVAILABLE:
                if (event.source == Source.PHYSICAL) changed = physical.add(event.net);
                else if (event.net != defaultNet) {
                    // Android reports a lost default only for the last one: a new one replaces it.
                    defaultNet = event.net;
                    defaultShape = null;
                    changed = true;
                }
                break;
            case LOST:
                if (event.source == Source.PHYSICAL) {
                    changed = physical.remove(event.net);
                    physicalShapes.remove(event.net);
                } else if (event.net == defaultNet) {
                    defaultNet = 0;
                    defaultShape = null;
                    changed = true;
                }
                break;
            case SHAPE: {
                if (event.shape == null) return;
                NetShape was;
                if (event.source == Source.PHYSICAL) {
                    if (!physical.contains(event.net)) return;
                    was = physicalShapes.put(event.net, event.shape);
                } else {
                    if (event.net != defaultNet) return;
                    was = defaultShape;
                    defaultShape = event.shape;
                }
                // The first shape of a network is its starting point; only a change is an event.
                changed = was != null && !was.equals(event.shape);
                break;
            }
            default:
                return;
        }
        boolean after = network();
        if (before && !after) networkGone(now, out);
        else if (!before && after) networkEvent(now, out);
        else if (after && changed && !baseline(now)) networkEvent(now, out);
    }

    /**
     * The physical networks the phone has now, against the ones known: each one gone is lost,
     * then each one new is available, as their callbacks would have said, so a network lost
     * while no callback was registered never lingers as a path to dial over.
     */
    private void reconcile(Set<Long> networks, long now, List<Effect> out) {
        if (phase == Phase.OFF_SCREEN) return;
        for (Long net : new ArrayList<>(physical)) {
            if (!networks.contains(net)) network(Event.lost(Source.PHYSICAL, net), now, out);
        }
        for (Long net : networks) {
            if (!physical.contains(net)) network(Event.available(Source.PHYSICAL, net), now, out);
        }
    }

    /** A real network change, with a network present. */
    private void networkEvent(long now, List<Effect> out) {
        out.add(Effect.networkChanged());
        ladder.reset();
        switch (phase) {
            case PARKED:
                parkedDoubt = true;
                return;
            case LIVE:
                race(now, Trigger.NETWORK, Timer.DEADLINE, NETWORK_DEADLINE_MS, out);
                dial(now, true, out);
                return;
            case RACING:
                // A newer path: the old session proves itself again, over it.
                disarm(Timer.GRACE, out);
                disarm(Timer.SPARE, out);
                probe(out);
                arm(Timer.DEADLINE, NETWORK_DEADLINE_MS, out);
                dial(now, true, out);
                return;
            case DIALING:
                if (landing == 0) dial(now, true, out);
                return;
            case BACKOFF:
            case NO_NETWORK:
                outage(now, Trigger.NETWORK);
                dial(now, true, out);
                return;
            default:
        }
    }

    /**
     * The last physical network is gone. Parked, nothing is noted: coming back, the networks
     * then differ from these (none) and a spare dials at once, and a network returning while
     * parked is a network event that notes the doubt.
     */
    private void networkGone(long now, List<Effect> out) {
        switch (phase) {
            case LIVE:
                race(now, Trigger.NO_NETWORK, Timer.GRACE, GRACE_MS, out);
                return;
            case RACING:
                // A probe sent over the path just lost proves nothing now: only one sent once a
                // network is back can settle the race.
                awaited = NO_PROOF;
                stopDialing(out);
                disarm(Timer.DEADLINE, out);
                disarm(Timer.SPARE, out);
                arm(Timer.GRACE, GRACE_MS, out);
                return;
            case DIALING:
            case BACKOFF:
                stopDialing(out);
                phase = Phase.NO_NETWORK;
                marked = true;
                return;
            default:
        }
    }

    private void heard(long handle, long quietMs, long now, List<Effect> out) {
        if (phase != Phase.LIVE || handle != owner || quietMs < SILENT_MS) return;
        race(now, Trigger.SILENCE, Timer.DEADLINE, SILENCE_DEADLINE_MS, out);
        dial(now, true, out);
    }

    private void proved(long handle, long probe, List<Effect> out) {
        if (phase == Phase.RACING && handle == owner && probe >= awaited) live(out);
    }

    private void liveLost(long handle, long now, List<Effect> out) {
        if (handle == 0 || handle != owner) return;
        if (phase == Phase.PARKED) {
            disarmAll(out);
            off();
            return;
        }
        if (phase == Phase.LIVE) ladder.reset();
        dropped();
        outage(now, Trigger.LOST);
        disarm(Timer.DEADLINE, out);
        disarm(Timer.SPARE, out);
        disarm(Timer.GRACE, out);
        disarm(Timer.MARK, out);
        keepDialing(now, out);
    }

    private void adopted(long handle, long now, List<Effect> out) {
        if (handle <= 0) return;
        gates.add(handle);
        if (phase == Phase.OFF_SCREEN || phase == Phase.PARKED) {
            // A switch that finished off screen: its session is kept like one parked here.
            if (phase == Phase.PARKED && owner != handle) out.add(Effect.closeParked(owner));
            if (phase == Phase.OFF_SCREEN) {
                phase = Phase.PARKED;
                parkedAt = now;
                parkedDoubt = false;
                arm(Timer.PARK, PARK_MS, out);
            }
            owner = handle;
            out.add(Effect.park(handle));
            return;
        }
        if (owner != 0 && owner != handle) out.add(Effect.dropLive(owner));
        // The attempt landing became this session: it is no longer an attempt to cancel.
        if (landing != 0) attempts.remove(landing);
        owner = handle;
        live(out);
        // A session that attached as the last network went: never live with no network.
        if (!network()) race(now, Trigger.NO_NETWORK, Timer.GRACE, GRACE_MS, out);
    }

    private void noSession(long now, List<Effect> out) {
        if (phase != Phase.SWITCHING) return;
        outage(now, Trigger.LOST);
        ladder.reset();
        dialOrWait(now, out);
    }

    private void listed(int attempt, long now, List<Effect> out) {
        // A second report for the attempt landing changes nothing.
        if (attempt == landing) return;
        boolean racing = phase == Phase.RACING;
        if (!attempts.containsKey(attempt) || landing != 0 || !racing && phase != Phase.DIALING) {
            if (attempts.remove(attempt) != null) {
                out.add(Effect.cancel(attempt));
                keepDialing(now, out);
            }
            return;
        }
        for (Iterator<Integer> others = attempts.keySet().iterator(); others.hasNext(); ) {
            int other = others.next();
            if (other == attempt) continue;
            others.remove();
            out.add(Effect.cancel(other));
        }
        landing = attempt;
        attempts.put(attempt, now + LANDING_DEADLINE_MS);
        dialDue = false;
        disarm(Timer.RETRY, out);
        armStall(now, out);
        if (racing) {
            // The spare reached the host before the old link proved itself: the old one is dead.
            out.add(Effect.dropLive(owner));
            dropped();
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
        keepDialing(now, out);
    }

    private void timer(Timer timer, int token, long now, List<Effect> out) {
        int i = timer.ordinal();
        if (!armed[i] || tokens[i] != token) return;
        armed[i] = false;
        switch (timer) {
            case RETRY:
                dialDue = true;
                keepDialing(now, out);
                return;
            case STALL:
                // Attempts past their deadline give their slots up: a dead path never holds the
                // next one, and a landing that never attaches never holds the link.
                for (Iterator<Map.Entry<Integer, Long>> all = attempts.entrySet().iterator(); all.hasNext(); ) {
                    Map.Entry<Integer, Long> entry = all.next();
                    if (entry.getValue() > now) continue;
                    if (entry.getKey() == landing) landing = 0;
                    all.remove();
                    out.add(Effect.cancel(entry.getKey()));
                }
                keepDialing(now, out);
                return;
            case SPARE:
                if (phase == Phase.RACING && network() && attempts.isEmpty()) dial(now, true, out);
                return;
            case GRACE:
            case DEADLINE:
                if (phase != Phase.RACING) return;
                out.add(Effect.dropLive(owner));
                dropped();
                disarm(Timer.DEADLINE, out);
                disarm(Timer.GRACE, out);
                disarm(Timer.SPARE, out);
                disarm(Timer.MARK, out);
                keepDialing(now, out);
                return;
            case PARK:
                if (phase != Phase.PARKED) return;
                out.add(Effect.closeParked(owner));
                owner = 0;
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
                stopDialing(out);
                ladder.reset();
                dialOrWait(now, out);
                return;
            case DIALING:
            case RACING:
                // A tap nudges a dial or a landing that may be lost in a dead path: a fresh one now.
                if (!network()) return;
                if (landing != 0) {
                    attempts.remove(landing);
                    out.add(Effect.cancel(landing));
                    landing = 0;
                }
                ladder.reset();
                dial(now, true, out);
                return;
            default:
        }
    }

    /** A switch to another computer, or its host gone: nothing of this link goes on. */
    private void leave(Phase next, List<Effect> out) {
        if (phase == Phase.OFF_SCREEN || phase == Phase.PARKED) return;
        cancelAll(out);
        disarmAll(out);
        // The switch (or the host's removal) closes the session it replaces.
        owner = 0;
        phase = next;
        marked = false;
        outageAt = -1;
        trigger = Trigger.NONE;
    }

    /**
     * The session on screen is in doubt: input waits for its probe, or {@code bound} (the
     * deadline, or with no network the grace) drops it.
     */
    private void race(long now, Trigger cause, Timer bound, long boundMs, List<Effect> out) {
        phase = Phase.RACING;
        outage(now, cause);
        marked = false;
        arm(Timer.MARK, MARK_MS, out);
        arm(bound, boundMs, out);
        if (network()) probe(out);
        else awaited = NO_PROOF;
    }

    /** The session on screen is gone: what follows is a dial (or a wait for a network). */
    private void dropped() {
        owner = 0;
        phase = Phase.DIALING;
        marked = true;
    }

    private void probe(List<Effect> out) {
        awaited = ++probes;
        out.add(Effect.probe(owner, awaited));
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
        dial(now, true, out);
    }

    /**
     * With no session on screen (or one racing): keeps the ladder going. The next dial goes out
     * when it is due and a slot is free, or at once when nothing is in flight or pending; the
     * phase follows what is left. Never strands a phase with nothing pending.
     */
    private void keepDialing(long now, List<Effect> out) {
        boolean racing = phase == Phase.RACING;
        if (!network()) {
            stopDialing(out);
            if (!racing) phase = Phase.NO_NETWORK;
            return;
        }
        if (landing == 0) {
            boolean idle = attempts.isEmpty() && !armed(Timer.RETRY);
            if ((dialDue || idle) && attempts.size() < MAX_RACERS) dial(now, false, out);
            else armStall(now, out);
        }
        if (!racing) phase = attempts.isEmpty() ? Phase.BACKOFF : Phase.DIALING;
    }

    /**
     * Adds an attempt. {@code replace} (a new path, or a tap): at the cap, the oldest one not
     * landing makes room; otherwise the dial waits for a slot. Arms the ladder's next dial.
     */
    private void dial(long now, boolean replace, List<Effect> out) {
        if (!network() || landing != 0) return;
        if (attempts.size() >= MAX_RACERS) {
            if (!replace) {
                dialDue = true;
                return;
            }
            Integer oldest = attempts.keySet().iterator().next();
            attempts.remove(oldest);
            out.add(Effect.cancel(oldest));
        }
        dialDue = false;
        long next = ladder.next(now);
        int attempt = ++lastAttempt;
        attempts.put(attempt, now + Math.max(DIAL_DEADLINE_MS, 2 * next));
        out.add(Effect.dial(attempt));
        arm(Timer.RETRY, next, out);
        armStall(now, out);
        if (phase != Phase.RACING) phase = Phase.DIALING;
    }

    /** Arms {@link Timer#STALL} for the earliest deadline in flight, or stops it with none. */
    private void armStall(long now, List<Effect> out) {
        long earliest = Long.MAX_VALUE;
        for (long deadline : attempts.values()) earliest = Math.min(earliest, deadline);
        if (earliest == Long.MAX_VALUE) {
            disarm(Timer.STALL, out);
            return;
        }
        if (armed(Timer.STALL) && stallAt == earliest) return;
        stallAt = earliest;
        arm(Timer.STALL, Math.max(0, earliest - now), out);
    }

    /** Nothing more dials: attempts cancelled, the ladder's timers stopped. */
    private void stopDialing(List<Effect> out) {
        cancelAll(out);
        dialDue = false;
        disarm(Timer.RETRY, out);
        disarm(Timer.STALL, out);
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
        out.add(new Effect(EffectKind.ARM, 0, 0, 0, timer, delayMs, tokens[i]));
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
        dialDue = false;
    }

    private void outage(long now, Trigger cause) {
        if (outageAt >= 0) return;
        outageAt = now;
        trigger = cause;
    }

    /** Off screen: the callbacks are unregistered, so what they said is forgotten. */
    private void off() {
        phase = Phase.OFF_SCREEN;
        owner = 0;
        physical.clear();
        defaultNet = 0;
        physicalShapes.clear();
        defaultShape = null;
        marked = false;
        outageAt = -1;
        trigger = Trigger.NONE;
        listenAt = -1;
        parkedDoubt = false;
    }
}
