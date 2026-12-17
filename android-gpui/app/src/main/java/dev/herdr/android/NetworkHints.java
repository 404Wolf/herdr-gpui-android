package dev.herdr.android;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Decides when the phone's path changed, to tell every Iroh connection (RemoteNative.networkChanged):
 * Android tells only Java of network changes, so an Iroh endpoint never looks for a new path by
 * itself.
 *
 * <p>A change is a physical network gained or lost (the last one too), a different default network
 * (also while another stays up), the default gone, or a new shape for a network already seen (a new
 * address, validation, transports). The same state reported again is none: callbacks registered
 * again report the networks the phone still has, and a network's first shape only describes it.
 *
 * <p>Independent of {@link LinkMachine}: its phase, its races and its baseline after a callback
 * starts decide nothing here, so a change is told while a dial is still in flight. One per process,
 * as the native hints it feeds are. Main thread.
 */
final class NetworkHints {
    private final Set<Long> physical = new HashSet<>();
    /** The default network, 0 for none. */
    private long defaultNet;
    private final Map<Long, LinkMachine.NetShape> shapes = new HashMap<>();

    /** Takes {@code event} in; whether the phone's path changed with it. */
    boolean changed(LinkMachine.Event event) {
        switch (event.kind) {
            case AVAILABLE:
                if (event.source == LinkMachine.Source.PHYSICAL) return physical.add(event.net);
                if (event.net == defaultNet) return false;
                defaultNet = event.net;
                return true;
            case LOST:
                if (event.source == LinkMachine.Source.PHYSICAL) {
                    shapes.remove(event.net);
                    return physical.remove(event.net);
                }
                if (event.net != defaultNet) return false;
                defaultNet = 0;
                return true;
            case SHAPE: {
                if (event.shape == null) return false;
                LinkMachine.NetShape was = shapes.put(event.net, event.shape);
                return was != null && !was.equals(event.shape);
            }
            case FOREGROUND:
            case NETWORKS:
                // The physical networks the phone has now: one lost while no callback was
                // registered is gone, one gained meanwhile is new.
                if (event.networks == null || physical.equals(event.networks)) return false;
                shapes.keySet().retainAll(event.networks);
                physical.clear();
                physical.addAll(event.networks);
                return true;
            default:
                return false;
        }
    }
}
