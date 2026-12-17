package dev.herdr.android;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Handler;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Turns the phone's network callbacks into {@link LinkMachine} events, on the main thread.
 *
 * <p>Two callbacks, because Tailscale is a VPN: the default network stays the VPN while Wi-Fi
 * gives way to cellular underneath it, so only the physical networks show the handover that
 * strands the old socket; the default one shows the VPN's own path coming and going.
 *
 * <p>A network's shape is what makes it a different path: validation, transports and
 * addresses. Bandwidth and signal strength are left out, so their frequent updates never reach
 * the machine as changes; a new address (a cell tower handoff) does. A network's shape is sent
 * once both its capabilities and its link properties have been seen.
 *
 * <p>Each callback is registered on its own: one Android refuses is retried on the next call to
 * {@link #listen}, and on a timer meanwhile (from {@link #RETRY_FIRST_MS}, doubling to
 * {@link #RETRY_MOST_MS}), so a phone left with no network and no callbacks still finds the
 * next one unattended; the other keeps working meanwhile.
 */
final class LinkNetworks {
    /** Transports that make a path different, as Android numbers them. */
    private static final int[] TRANSPORTS = {
        NetworkCapabilities.TRANSPORT_CELLULAR, NetworkCapabilities.TRANSPORT_WIFI,
        NetworkCapabilities.TRANSPORT_BLUETOOTH, NetworkCapabilities.TRANSPORT_ETHERNET,
        NetworkCapabilities.TRANSPORT_VPN, NetworkCapabilities.TRANSPORT_USB,
    };

    static final long RETRY_FIRST_MS = 1_000;
    static final long RETRY_MOST_MS = 30_000;

    private final ConnectivityManager connectivity;
    private final Handler main;
    private final Consumer<LinkMachine.Event> sink;
    private final Watch physical = new Watch(LinkMachine.Source.PHYSICAL);
    private final Watch defaults = new Watch(LinkMachine.Source.DEFAULT);
    /**
     * The callbacks should be registered: the terminal is on screen or its session parked, or
     * for {@link NetworkWatch}, the process lives.
     */
    private boolean listening;
    /** The wait before the next try at a refused registration; 0 while none is pending. */
    private long retryMs;
    private final Runnable retry = () -> {
        if (listening) listen(true);
    };

    LinkNetworks(Context context, Handler main, Consumer<LinkMachine.Event> sink) {
        this.connectivity = context.getSystemService(ConnectivityManager.class);
        this.main = main;
        this.sink = sink;
    }

    /**
     * Registers the callbacks ({@code true}) or drops them; a callback that could not be
     * registered before is tried again. Main thread.
     */
    void listen(boolean on) {
        if (connectivity == null) return;
        listening = on;
        if (!on) {
            main.removeCallbacks(retry);
            retryMs = 0;
            // Listening again starts from the phone's networks then (a FOREGROUND's).
            physical.missed = false;
            defaults.missed = false;
            unregister(physical);
            unregister(defaults);
            return;
        }
        if (!physical.registered) {
            register(physical, () -> connectivity.registerNetworkCallback(new NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build(), physical, main));
        }
        if (!defaults.registered) register(defaults, () -> connectivity.registerDefaultNetworkCallback(defaults, main));
        // Bitwise: each recovery is taken.
        if (physical.recovered() | defaults.recovered()) {
            // Posted: listen may run inside a machine step, which must not take another.
            main.post(() -> {
                if (listening) sink.accept(LinkMachine.Event.networks(physicalNow()));
            });
        }
        main.removeCallbacks(retry);
        if (physical.registered && defaults.registered) {
            retryMs = 0;
            return;
        }
        // Refused: once a registration takes, Android reports the networks the phone has then.
        retryMs = retryMs == 0 ? RETRY_FIRST_MS : Math.min(RETRY_MOST_MS, retryMs * 2);
        main.postDelayed(retry, retryMs);
    }

    /**
     * The physical networks with internet the phone has now (Android's request, as the physical
     * callback's, leaves out VPNs): the machine's starting point when the terminal comes on
     * screen. Main thread.
     */
    Set<Long> physicalNow() {
        Set<Long> now = new HashSet<>();
        Network[] all = allNetworks();
        if (all == null) return now;
        try {
            for (Network network : all) {
                if (physical(connectivity.getNetworkCapabilities(network))) now.add(network.getNetworkHandle());
            }
        } catch (RuntimeException unavailable) {
            android.util.Log.w("herdr-link", "networks unreadable: " + unavailable);
        }
        return now;
    }

    /**
     * The phone's networks now, as both callbacks would report them: the physical ones, the
     * default (0 for none) and the shape of each of them. What Android could not say is left
     * unknown rather than read as gone. Main thread.
     */
    NetworkHints.Snapshot now() {
        Long defaultNet = null;
        Set<Long> physicalNets = null;
        Map<Long, LinkMachine.NetShape> shapes = new HashMap<>();
        if (connectivity == null) return new NetworkHints.Snapshot(null, null, shapes);
        try {
            Network active = connectivity.getActiveNetwork();
            defaultNet = active == null ? 0L : active.getNetworkHandle();
        } catch (RuntimeException unavailable) {
            android.util.Log.w("herdr-link", "default network unreadable: " + unavailable);
        }
        Network[] all = allNetworks();
        if (all == null) return new NetworkHints.Snapshot(null, defaultNet, shapes);
        try {
            Set<Long> found = new HashSet<>();
            for (Network network : all) {
                long net = network.getNetworkHandle();
                NetworkCapabilities caps = connectivity.getNetworkCapabilities(network);
                if (physical(caps)) found.add(net);
                boolean isDefault = defaultNet != null && net == defaultNet;
                if (!isDefault && !found.contains(net)) continue;
                LinkProperties properties = connectivity.getLinkProperties(network);
                if (caps != null && properties != null) shapes.put(net, shape(caps, where(properties)));
            }
            physicalNets = found;
        } catch (RuntimeException unavailable) {
            android.util.Log.w("herdr-link", "networks unreadable: " + unavailable);
        }
        return new NetworkHints.Snapshot(physicalNets, defaultNet, shapes);
    }

    /** Every network Android has, or null when it could not say. */
    private Network[] allNetworks() {
        if (connectivity == null) return null;
        try {
            return connectivity.getAllNetworks();
        } catch (RuntimeException unavailable) {
            android.util.Log.w("herdr-link", "networks unreadable: " + unavailable);
            return null;
        }
    }

    private static boolean physical(NetworkCapabilities caps) {
        return caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN);
    }

    /** A network's interface and addresses, sorted: a new address is a new path. */
    private static String where(LinkProperties properties) {
        List<String> all = new ArrayList<>();
        for (LinkAddress address : properties.getLinkAddresses()) all.add(address.toString());
        Collections.sort(all);
        return properties.getInterfaceName() + " " + String.join(",", all);
    }

    private static LinkMachine.NetShape shape(NetworkCapabilities caps, String where) {
        int transports = 0;
        for (int transport : TRANSPORTS) {
            if (caps.hasTransport(transport)) transports |= 1 << transport;
        }
        return new LinkMachine.NetShape(
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED), transports, where);
    }

    private void register(Watch watch, Runnable registration) {
        try {
            registration.run();
            watch.registered = true;
        } catch (RuntimeException failure) {
            watch.missed = true;
            // Without it the ladder still reconnects; it just cannot jump ahead on a network
            // change. Tried again on the next listen.
            android.util.Log.w("herdr-link", watch.source + " network callback unavailable: " + failure);
        }
    }

    private void unregister(Watch watch) {
        watch.forget();
        if (!watch.registered) return;
        watch.registered = false;
        try {
            connectivity.unregisterNetworkCallback(watch);
        } catch (RuntimeException ignored) {
            // Already gone.
        }
    }

    /** One callback's networks, delivered on {@link #main} (it is registered with that handler). */
    private final class Watch extends ConnectivityManager.NetworkCallback {
        private final LinkMachine.Source source;
        private boolean registered;
        /**
         * Refused since it last listened: the networks it would have reported meanwhile are
         * unknown, so its next registration is followed by the phone's networks then (a network
         * lost meanwhile has no callback to say so).
         */
        private boolean missed;
        private final Map<Long, NetworkCapabilities> capabilities = new HashMap<>();
        private final Map<Long, String> addresses = new HashMap<>();

        Watch(LinkMachine.Source source) {
            this.source = source;
        }

        /** Registered after a refusal: true once. */
        boolean recovered() {
            if (!missed || !registered) return false;
            missed = false;
            return true;
        }

        void forget() {
            capabilities.clear();
            addresses.clear();
        }

        @Override public void onAvailable(Network network) {
            if (!listening) return;
            long net = network.getNetworkHandle();
            // Android reports a lost default only for the last one: a new default replaces it.
            if (source == LinkMachine.Source.DEFAULT) {
                capabilities.keySet().retainAll(Collections.singleton(net));
                addresses.keySet().retainAll(Collections.singleton(net));
            }
            sink.accept(LinkMachine.Event.available(source, net));
        }

        @Override public void onLost(Network network) {
            if (!listening) return;
            long net = network.getNetworkHandle();
            capabilities.remove(net);
            addresses.remove(net);
            sink.accept(LinkMachine.Event.lost(source, net));
        }

        @Override public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
            if (!listening) return;
            long net = network.getNetworkHandle();
            capabilities.put(net, caps);
            shape(net);
        }

        @Override public void onLinkPropertiesChanged(Network network, LinkProperties properties) {
            if (!listening) return;
            long net = network.getNetworkHandle();
            addresses.put(net, where(properties));
            shape(net);
        }

        private void shape(long net) {
            NetworkCapabilities caps = capabilities.get(net);
            String where = addresses.get(net);
            if (caps == null || where == null) return;
            sink.accept(LinkMachine.Event.shape(source, net, LinkNetworks.shape(caps, where)));
        }
    }
}
