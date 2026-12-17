package dev.herdr.android;

import static dev.herdr.android.LinkMachine.Source.DEFAULT;
import static dev.herdr.android.LinkMachine.Source.PHYSICAL;
import static org.junit.Assert.assertEquals;

import dev.herdr.android.LinkMachine.Event;
import dev.herdr.android.LinkMachine.NetShape;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.Test;

/** When the phone tells its Iroh connections that its path changed (NetworkHints). */
public class NetworkHintsTest {
    private static final long WIFI = 100;
    private static final long CELL = 101;
    private static final long VPN = 102;
    private static final NetShape WIFI_HOME = new NetShape(true, 1 << 1, "wlan0 192.168.1.20/24");
    private static final NetShape WIFI_NEW_ADDRESS = new NetShape(true, 1 << 1, "wlan0 192.168.1.31/24");
    private static final NetShape WIFI_UNVALIDATED = new NetShape(false, 1 << 1, "wlan0 192.168.1.20/24");

    /** Which of {@code events} were changes, in order. */
    private static List<Boolean> told(NetworkHints hints, Event... events) {
        List<Boolean> out = new ArrayList<>();
        for (Event event : events) out.add(hints.changed(event));
        return out;
    }

    /** A phone on Wi-Fi and cellular, Wi-Fi the default, as the callbacks first report it. */
    private static NetworkHints onWifiAndCell() {
        NetworkHints hints = new NetworkHints();
        told(hints, Event.foreground(0, LinkRig.nets(WIFI, CELL)), Event.available(PHYSICAL, WIFI),
                Event.available(PHYSICAL, CELL), Event.available(DEFAULT, WIFI),
                Event.shape(PHYSICAL, WIFI, WIFI_HOME));
        return hints;
    }

    @Test
    public void theNetworksFirstReportedAreAChangeAndReportedAgainAreNone() {
        NetworkHints hints = new NetworkHints();
        assertEquals(Arrays.asList(true, false, true, true, false),
                told(hints, Event.available(PHYSICAL, WIFI), Event.available(PHYSICAL, WIFI),
                        Event.available(PHYSICAL, CELL), Event.available(DEFAULT, WIFI),
                        Event.shape(PHYSICAL, WIFI, WIFI_HOME)));
        // The callbacks registered again (back on screen) report the same networks.
        assertEquals(Arrays.asList(false, false, false, false, false),
                told(hints, Event.foreground(0, LinkRig.nets(WIFI, CELL)), Event.available(PHYSICAL, WIFI),
                        Event.available(PHYSICAL, CELL), Event.available(DEFAULT, WIFI),
                        Event.shape(PHYSICAL, WIFI, WIFI_HOME)));
    }

    /**
     * Review of PR #142: a different default network while both are still up is a change, even
     * at once after the callbacks began (LinkMachine's baseline decides nothing here).
     */
    @Test
    public void aDifferentDefaultWhileAnotherNetworkStaysUpIsAChange() {
        NetworkHints hints = onWifiAndCell();
        assertEquals(Arrays.asList(true, false), told(hints, Event.available(DEFAULT, CELL),
                Event.available(DEFAULT, CELL)));
        // Through the VPN: its own default comes and goes.
        assertEquals(Arrays.asList(true, true), told(hints, Event.available(DEFAULT, VPN),
                Event.lost(DEFAULT, VPN)));
        assertEquals(Arrays.asList(false), told(hints, Event.lost(DEFAULT, VPN)));
    }

    /** Review of PR #142: the last network lost is told too, as each one gained and lost. */
    @Test
    public void everyPhysicalNetworkGainedOrLostIsAChangeTheLastOneToo() {
        NetworkHints hints = onWifiAndCell();
        assertEquals(Arrays.asList(true, false, true, true),
                told(hints, Event.lost(PHYSICAL, WIFI), Event.lost(PHYSICAL, WIFI), Event.lost(PHYSICAL, CELL),
                        Event.available(PHYSICAL, WIFI)));
    }

    @Test
    public void aKnownNetworksNewShapeIsAChangeItsFirstIsNone() {
        NetworkHints hints = onWifiAndCell();
        assertEquals(Arrays.asList(false, true, true, false),
                told(hints, Event.shape(PHYSICAL, WIFI, WIFI_HOME), Event.shape(PHYSICAL, WIFI, WIFI_NEW_ADDRESS),
                        Event.shape(PHYSICAL, WIFI, WIFI_UNVALIDATED), Event.shape(PHYSICAL, CELL, WIFI_HOME)));
        // A network lost and back starts over: its first shape then only describes it.
        assertEquals(Arrays.asList(true, true, false),
                told(hints, Event.lost(PHYSICAL, WIFI), Event.available(PHYSICAL, WIFI),
                        Event.shape(PHYSICAL, WIFI, WIFI_HOME)));
    }

    /** Networks that came and went while no callback was registered are told on return. */
    @Test
    public void theNetworksOnReturnTellWhatChangedOffScreen() {
        NetworkHints hints = onWifiAndCell();
        assertEquals(Arrays.asList(true, false, true),
                told(hints, Event.networks(LinkRig.nets(CELL)), Event.foreground(0, LinkRig.nets(CELL)),
                        Event.foreground(0, LinkRig.nets(CELL, WIFI))));
        // Wi-Fi was gone meanwhile: its old shape is forgotten.
        assertEquals(Arrays.asList(false), told(hints, Event.shape(PHYSICAL, WIFI, WIFI_NEW_ADDRESS)));
    }

    @Test
    public void otherEventsAreNoChange() {
        NetworkHints hints = onWifiAndCell();
        assertEquals(Arrays.asList(false, false, false),
                told(hints, Event.background(), Event.userRetry(), Event.heard(1, 5_000)));
    }
}
