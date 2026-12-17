package dev.herdr.android;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Decides when the phone's path changed, and then tells every Iroh connection
 * ({@code tell}, RemoteNative.networkChanged in the app): Android tells only Java of network
 * changes, so an Iroh endpoint never looks for a new path by itself.
 *
 * <p>A change is a physical network gained or lost (the last one too), a different default network
 * (also while another stays up), the default gone, or a new shape for a network already seen (a new
 * address, validation, transports). The same state reported again is none: callbacks registered
 * again report the networks the phone still has, and a network's first shape only describes it.
 *
 * <p>Callbacks say only what changed while they were registered, so on each resume, and once a
 * refused callback registers, the phone's networks then ({@code now}: the physical ones, the
 * default, their shapes) are compared with what was last known. A default that went away meanwhile
 * is a change, and so its return is one too.
 *
 * <p>Shapes are kept for the networks the phone has (the physical ones and the default, which is
 * a VPN's alone) and forgotten when they go.
 *
 * <p>Independent of {@link LinkMachine}: its phase, its races and its baseline after a callback
 * starts decide nothing here, so a change is told while a dial is still in flight. One per process
 * ({@link NetworkWatch}), as the native hints it feeds are. Main thread.
 */
final class NetworkHints {
    /**
     * The phone's networks at one moment, as far as Android could say: what it could not read is
     * unknown (null, or a shape left out), not gone.
     */
    static final class Snapshot {
        /** Null: unknown. */
        final Set<Long> physical;
        /** 0 for none; null: unknown. */
        final Long defaultNet;
        /** The shapes read, of the physical networks and the default. */
        final Map<Long, LinkMachine.NetShape> shapes;

        Snapshot(Set<Long> physical, Long defaultNet, Map<Long, LinkMachine.NetShape> shapes) {
            this.physical = physical == null ? null : Collections.unmodifiableSet(new HashSet<>(physical));
            this.defaultNet = defaultNet;
            this.shapes = Collections.unmodifiableMap(new HashMap<>(shapes));
        }
    }

    private final Supplier<Snapshot> now;
    private final Runnable tell;
    private final Set<Long> physical = new HashSet<>();
    /** The default network, 0 for none. */
    private long defaultNet;
    private final Map<Long, LinkMachine.NetShape> shapes = new HashMap<>();

    NetworkHints(Supplier<Snapshot> now, Runnable tell) {
        this.now = now;
        this.tell = tell;
    }

    /** The phone is in front again: what changed while callbacks may have been held back. */
    void resume() {
        if (reconcile(now.get())) tell.run();
    }

    /** A callback's {@code event}. */
    void take(LinkMachine.Event event) {
        if (changed(event)) tell.run();
    }

    private boolean changed(LinkMachine.Event event) {
        switch (event.kind) {
            case AVAILABLE:
                if (event.source == LinkMachine.Source.PHYSICAL) return physical.add(event.net);
                if (event.net == defaultNet) return false;
                retireDefault();
                defaultNet = event.net;
                return true;
            case LOST:
                if (event.source == LinkMachine.Source.PHYSICAL) {
                    if (!physical.remove(event.net)) return false;
                    if (event.net != defaultNet) shapes.remove(event.net);
                    return true;
                }
                if (event.net != defaultNet) return false;
                retireDefault();
                return true;
            case SHAPE: {
                if (event.shape == null || !known(event.net)) return false;
                LinkMachine.NetShape was = shapes.put(event.net, event.shape);
                return was != null && !was.equals(event.shape);
            }
            case NETWORKS:
                // A refused callback registered: what it missed is in the phone's networks now.
                return reconcile(now.get());
            default:
                return false;
        }
    }

    private boolean reconcile(Snapshot snapshot) {
        // What could not be read stays as it was known: never a loss, never a new shape.
        Set<Long> nowPhysical = new HashSet<>(snapshot.physical != null ? snapshot.physical : physical);
        long nowDefault = snapshot.defaultNet != null ? snapshot.defaultNet : defaultNet;
        boolean changed = !physical.equals(nowPhysical) || defaultNet != nowDefault;
        for (Map.Entry<Long, LinkMachine.NetShape> entry : snapshot.shapes.entrySet()) {
            LinkMachine.NetShape was = shapes.get(entry.getKey());
            if (was != null && !was.equals(entry.getValue())) changed = true;
        }
        Map<Long, LinkMachine.NetShape> was = new HashMap<>(shapes);
        physical.clear();
        physical.addAll(nowPhysical);
        defaultNet = nowDefault;
        shapes.clear();
        for (long net : physical) keepShape(net, snapshot, was);
        if (defaultNet != 0) keepShape(defaultNet, snapshot, was);
        return changed;
    }

    /** {@code net}'s shape as read, or as it was known if it could not be. */
    private void keepShape(long net, Snapshot snapshot, Map<Long, LinkMachine.NetShape> was) {
        LinkMachine.NetShape shape = snapshot.shapes.containsKey(net) ? snapshot.shapes.get(net) : was.get(net);
        if (shape != null) shapes.put(net, shape);
    }

    /** The default is no longer: its shape goes too, unless it is physical as well. */
    private void retireDefault() {
        if (defaultNet != 0 && !physical.contains(defaultNet)) shapes.remove(defaultNet);
        defaultNet = 0;
    }

    private boolean known(long net) {
        return physical.contains(net) || net != 0 && net == defaultNet;
    }
}
