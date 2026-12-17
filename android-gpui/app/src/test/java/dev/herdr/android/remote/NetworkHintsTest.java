package dev.herdr.android;

import static dev.herdr.android.LinkMachine.Source.DEFAULT;
import static dev.herdr.android.LinkMachine.Source.PHYSICAL;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import dev.herdr.android.LinkMachine.Event;
import dev.herdr.android.LinkMachine.NetShape;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.Test;

/** When the phone tells its Iroh connections that its path changed (NetworkHints). */
public class NetworkHintsTest {
    private static final long WIFI = 100;
    private static final long CELL = 101;
    private static final long VPN = 102;
    private static final long OTHER_VPN = 103;
    private static final NetShape WIFI_HOME = new NetShape(true, 1 << 1, "wlan0 192.168.1.20/24");
    private static final NetShape WIFI_NEW_ADDRESS = new NetShape(true, 1 << 1, "wlan0 192.168.1.31/24");
    private static final NetShape WIFI_UNVALIDATED = new NetShape(false, 1 << 1, "wlan0 192.168.1.20/24");
    private static final NetShape VPN_HOME = new NetShape(true, 1 << 4, "tun0 100.64.0.7/32");
    private static final NetShape VPN_NEW_ADDRESS = new NetShape(true, 1 << 4, "tun0 100.64.0.9/32");

    /** The phone's networks as Android reads them now, and the hints told to Iroh. */
    private static final class Phone {
        /** Null: Android could not say. */
        Set<Long> physical = LinkRig.none();
        /** Null: Android could not say. */
        Long defaultNet = 0L;
        final Map<Long, NetShape> shapes = new HashMap<>();
        int tells;
        final NetworkHints hints = new NetworkHints(
                () -> new NetworkHints.Snapshot(physical, defaultNet, shapes), () -> tells++);

        /** Which of {@code events} Iroh was told of, in order. */
        List<Boolean> told(Event... events) {
            List<Boolean> out = new ArrayList<>();
            for (Event event : events) {
                int before = tells;
                hints.take(event);
                out.add(tells > before);
            }
            return out;
        }

        boolean resumed() {
            int before = tells;
            hints.resume();
            return tells > before;
        }
    }

    /** On Wi-Fi and cellular, Wi-Fi the default, as the first screen found it. */
    private static Phone onWifiAndCell() {
        Phone phone = new Phone();
        phone.physical = LinkRig.nets(WIFI, CELL);
        phone.defaultNet = WIFI;
        phone.shapes.put(WIFI, WIFI_HOME);
        phone.resumed();
        return phone;
    }

    /** On Wi-Fi through a VPN, the VPN the default, as the first screen found it. */
    private static Phone throughVpn() {
        Phone phone = new Phone();
        phone.physical = LinkRig.nets(WIFI);
        phone.defaultNet = VPN;
        phone.shapes.put(WIFI, WIFI_HOME);
        phone.shapes.put(VPN, VPN_HOME);
        phone.resumed();
        return phone;
    }

    @Test
    public void theNetworksFirstFoundAreAChangeAndReportedAgainAreNone() {
        Phone phone = new Phone();
        phone.physical = LinkRig.nets(WIFI, CELL);
        phone.defaultNet = WIFI;
        phone.shapes.put(WIFI, WIFI_HOME);
        assertTrue(phone.resumed());
        assertFalse(phone.resumed());
        // The callbacks, registered after, report the same networks.
        assertEquals(Arrays.asList(false, false, false, false),
                phone.told(Event.available(PHYSICAL, WIFI), Event.available(PHYSICAL, CELL),
                        Event.available(DEFAULT, WIFI), Event.shape(PHYSICAL, WIFI, WIFI_HOME)));
        assertEquals(1, phone.tells);
    }

    /**
     * Review of PR #142: a different default network while both are still up is a change, even
     * at once after the callbacks began (LinkMachine's baseline decides nothing here).
     */
    @Test
    public void aDifferentDefaultWhileAnotherNetworkStaysUpIsAChange() {
        Phone phone = onWifiAndCell();
        assertEquals(Arrays.asList(true, false),
                phone.told(Event.available(DEFAULT, CELL), Event.available(DEFAULT, CELL)));
        // Through the VPN: its own default comes and goes.
        assertEquals(Arrays.asList(true, true, false),
                phone.told(Event.available(DEFAULT, VPN), Event.lost(DEFAULT, VPN), Event.lost(DEFAULT, VPN)));
    }

    /** Review of PR #142: the last network lost is told too, as each one gained and lost. */
    @Test
    public void everyPhysicalNetworkGainedOrLostIsAChangeTheLastOneToo() {
        Phone phone = onWifiAndCell();
        assertEquals(Arrays.asList(true, false, true, true),
                phone.told(Event.lost(PHYSICAL, WIFI), Event.lost(PHYSICAL, WIFI), Event.lost(PHYSICAL, CELL),
                        Event.available(PHYSICAL, WIFI)));
    }

    @Test
    public void aKnownNetworksNewShapeIsAChangeItsFirstIsNone() {
        Phone phone = onWifiAndCell();
        assertEquals(Arrays.asList(false, true, true, false),
                phone.told(Event.shape(PHYSICAL, WIFI, WIFI_HOME), Event.shape(PHYSICAL, WIFI, WIFI_NEW_ADDRESS),
                        Event.shape(PHYSICAL, WIFI, WIFI_UNVALIDATED), Event.shape(PHYSICAL, CELL, WIFI_HOME)));
        // A network lost and back starts over: its first shape then only describes it. (Wi-Fi was
        // the default as well, so both callbacks lose it.)
        assertEquals(Arrays.asList(true, true, true, false),
                phone.told(Event.lost(PHYSICAL, WIFI), Event.lost(DEFAULT, WIFI),
                        Event.available(PHYSICAL, WIFI), Event.shape(PHYSICAL, WIFI, WIFI_HOME)));
    }

    /**
     * Review of PR #145: the VPN's default went away while callbacks were held back, Wi-Fi still
     * up. The resume says so, and the VPN's return is told, not taken for the default already known.
     */
    @Test
    public void aDefaultGoneWhileCallbacksWereHeldBackIsToldOnResumeAndSoIsItsReturn() {
        Phone phone = throughVpn();
        phone.defaultNet = 0L;
        phone.shapes.remove(VPN);
        assertTrue(phone.resumed());
        assertEquals(Arrays.asList(true, false),
                phone.told(Event.available(DEFAULT, VPN), Event.shape(DEFAULT, VPN, VPN_HOME)));
    }

    /** The physical networks or a known network's shape that changed meanwhile, on resume. */
    @Test
    public void networksOrShapesChangedMeanwhileAreToldOnResume() {
        Phone phone = onWifiAndCell();
        phone.physical = LinkRig.nets(CELL);
        assertTrue(phone.resumed());
        assertFalse(phone.resumed());
        phone.physical = LinkRig.nets(CELL, WIFI);
        phone.shapes.put(WIFI, WIFI_NEW_ADDRESS);
        assertTrue(phone.resumed());
        phone.shapes.put(WIFI, WIFI_UNVALIDATED);
        assertTrue(phone.resumed());
    }

    /** A refused callback that registers at last: the networks it missed are read then. */
    @Test
    public void aCallbackRegisteredAtLastToldWhatItMissed() {
        Phone phone = throughVpn();
        phone.defaultNet = 0L;
        // The event carries only the physical networks; the phone's default is read as well.
        assertEquals(Arrays.asList(true, false),
                phone.told(Event.networks(LinkRig.nets(WIFI)), Event.networks(LinkRig.nets(WIFI))));
    }

    /**
     * Review of PR #145: the VPN's shape lives as long as it is the default, whatever the physical
     * networks do, so its new address is told.
     */
    @Test
    public void theDefaultVpnsShapeOutlivesChangesToThePhysicalNetworks() {
        Phone phone = throughVpn();
        assertEquals(Arrays.asList(true, true),
                phone.told(Event.available(PHYSICAL, CELL), Event.shape(DEFAULT, VPN, VPN_NEW_ADDRESS)));
        phone.physical = LinkRig.nets(CELL);
        phone.shapes.remove(WIFI);
        phone.shapes.put(VPN, VPN_NEW_ADDRESS);
        assertTrue(phone.resumed());
        assertEquals(Arrays.asList(true), phone.told(Event.shape(DEFAULT, VPN, VPN_HOME)));
    }

    /**
     * Review of PR #145: a default that is no longer forgets its shape, whether lost or replaced,
     * so a later network with its handle starts over. A physical one keeps its own.
     */
    @Test
    public void aDefaultThatIsNoLongerForgetsItsShape() {
        Phone phone = throughVpn();
        assertEquals(Arrays.asList(true, true, false),
                phone.told(Event.lost(DEFAULT, VPN), Event.available(DEFAULT, VPN),
                        Event.shape(DEFAULT, VPN, VPN_NEW_ADDRESS)));
        assertEquals(Arrays.asList(true, true, false),
                phone.told(Event.available(DEFAULT, OTHER_VPN), Event.available(DEFAULT, VPN),
                        Event.shape(DEFAULT, VPN, VPN_HOME)));
        // Wi-Fi as the default, then no longer: it is still physical, so its shape stays.
        assertEquals(Arrays.asList(true, true, true),
                phone.told(Event.available(DEFAULT, WIFI), Event.lost(DEFAULT, WIFI),
                        Event.shape(PHYSICAL, WIFI, WIFI_NEW_ADDRESS)));
    }

    /** A shape for a network the phone does not have is kept for nothing. */
    @Test
    public void aShapeForANetworkNotHeldIsNoChangeAndNotKept() {
        Phone phone = onWifiAndCell();
        assertEquals(Arrays.asList(false, false, true, false),
                phone.told(Event.shape(DEFAULT, VPN, VPN_HOME), Event.shape(DEFAULT, VPN, VPN_NEW_ADDRESS),
                        Event.available(DEFAULT, VPN), Event.shape(DEFAULT, VPN, VPN_HOME)));
    }

    /**
     * Review of PR #145: a shape Android could not read on resume (the VPN's link properties, say)
     * is not forgotten, so the VPN's next new address is told.
     */
    @Test
    public void aShapeUnreadableOnResumeKeepsTheOneKnown() {
        Phone phone = throughVpn();
        phone.shapes.remove(VPN);
        assertFalse(phone.resumed());
        assertEquals(Arrays.asList(true), phone.told(Event.shape(DEFAULT, VPN, VPN_NEW_ADDRESS)));
    }

    /**
     * Review of PR #145: networks Android could not list on resume are unknown, not lost, and so
     * is a default it could not read. A network still there keeps its shape.
     */
    @Test
    public void networksUnreadableOnResumeAreNoLoss() {
        Phone phone = onWifiAndCell();
        phone.physical = null;
        phone.defaultNet = null;
        phone.shapes.clear();
        assertFalse(phone.resumed());
        assertEquals(Arrays.asList(true), phone.told(Event.shape(PHYSICAL, WIFI, WIFI_NEW_ADDRESS)));
        // Read again: the default gone is told.
        phone.physical = LinkRig.nets(WIFI, CELL);
        phone.defaultNet = 0L;
        assertTrue(phone.resumed());
    }

    @Test
    public void otherEventsAreNoChange() {
        Phone phone = onWifiAndCell();
        assertEquals(Arrays.asList(false, false, false, false),
                phone.told(Event.background(), Event.userRetry(), Event.heard(1, 5_000),
                        Event.foreground(0, LinkRig.nets(CELL))));
    }
}
