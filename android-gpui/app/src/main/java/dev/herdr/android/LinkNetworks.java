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
import java.util.List;
import java.util.Map;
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
 */
final class LinkNetworks {
    /** Transports that make a path different, as Android numbers them. */
    private static final int[] TRANSPORTS = {
        NetworkCapabilities.TRANSPORT_CELLULAR, NetworkCapabilities.TRANSPORT_WIFI,
        NetworkCapabilities.TRANSPORT_BLUETOOTH, NetworkCapabilities.TRANSPORT_ETHERNET,
        NetworkCapabilities.TRANSPORT_VPN, NetworkCapabilities.TRANSPORT_USB,
    };

    private final ConnectivityManager connectivity;
    private final Handler main;
    private final Consumer<LinkMachine.Event> sink;
    private final Watch physical = new Watch(LinkMachine.Source.PHYSICAL);
    private final Watch defaults = new Watch(LinkMachine.Source.DEFAULT);
    private boolean listening;

    LinkNetworks(Context context, Handler main, Consumer<LinkMachine.Event> sink) {
        this.connectivity = context.getSystemService(ConnectivityManager.class);
        this.main = main;
        this.sink = sink;
    }

    /** Registers the callbacks ({@code true}) or drops them. Main thread. */
    void listen(boolean on) {
        if (on == listening || connectivity == null) return;
        listening = on;
        if (on) {
            try {
                connectivity.registerNetworkCallback(new NetworkRequest.Builder()
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        .build(), physical, main);
                connectivity.registerDefaultNetworkCallback(defaults, main);
            } catch (RuntimeException failure) {
                // Without callbacks the ladder still reconnects; it just cannot jump ahead
                // on a network change.
                android.util.Log.w("herdr-link", "network callbacks unavailable: " + failure);
            }
            return;
        }
        unregister(physical);
        unregister(defaults);
    }

    private void unregister(Watch watch) {
        watch.forget();
        try {
            connectivity.unregisterNetworkCallback(watch);
        } catch (RuntimeException ignored) {
            // Never registered.
        }
    }

    /** One callback's networks, delivered on {@link #main} (it is registered with that handler). */
    private final class Watch extends ConnectivityManager.NetworkCallback {
        private final LinkMachine.Source source;
        private final Map<Long, NetworkCapabilities> capabilities = new HashMap<>();
        private final Map<Long, String> addresses = new HashMap<>();

        Watch(LinkMachine.Source source) {
            this.source = source;
        }

        void forget() {
            capabilities.clear();
            addresses.clear();
        }

        @Override public void onAvailable(Network network) {
            if (!listening) return;
            sink.accept(LinkMachine.Event.available(source, network.getNetworkHandle()));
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
            List<String> all = new ArrayList<>();
            for (LinkAddress address : properties.getLinkAddresses()) all.add(address.toString());
            Collections.sort(all);
            addresses.put(net, properties.getInterfaceName() + " " + String.join(",", all));
            shape(net);
        }

        private void shape(long net) {
            NetworkCapabilities caps = capabilities.get(net);
            String where = addresses.get(net);
            if (caps == null || where == null) return;
            int transports = 0;
            for (int transport : TRANSPORTS) {
                if (caps.hasTransport(transport)) transports |= 1 << transport;
            }
            sink.accept(LinkMachine.Event.shape(source, net, new LinkMachine.NetShape(
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED), transports, where)));
        }
    }
}
