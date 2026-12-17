package dev.herdr.android;

/**
 * A pick made while the phone is still switching machines (factory audit,
 * PR 6): the rail's, the machine picker's or a pin's. The latest one is kept
 * (a newer pick replaces an older) and runs once the switch settles, instead
 * of being dropped. Pure: the activity runs it.
 */
final class HostPick {
    /** The saved profile to show, and the terminal there (null: its landing, its Deacon). */
    final String hostId, pane;
    final boolean picked;
    /** A pin, verified again where it opens; null for a rail or picker pick. */
    final Pins.Pin pin;

    HostPick(String hostId, String pane, boolean picked, Pins.Pin pin) {
        this.hostId = hostId;
        this.pane = pane;
        this.picked = picked;
        this.pin = pin;
    }

    /** What a pick of another machine does now. */
    enum Now {
        /** A switch is in flight: the pick waits for it to settle (the latest pick wins). */
        WAIT,
        /** That machine is already on screen. */
        HERE,
        /** Its host key was never trusted: Remote hosts first. */
        TRUST_FIRST,
        /** No network at all: shown from its cache, with nothing to wait on. */
        OFFLINE,
        /** Shown from its cache while the connector opens its session. */
        CONNECT
    }

    /**
     * In this order: a switch in flight ({@code switching}) holds every pick, even of the machine
     * on screen ({@code here}); then an untrusted machine; and only then is {@code offline} asked.
     */
    static Now now(boolean switching, boolean here, boolean trusted, java.util.function.BooleanSupplier offline) {
        if (switching) return Now.WAIT;
        if (here) return Now.HERE;
        if (!trusted) return Now.TRUST_FIRST;
        return offline.getAsBoolean() ? Now.OFFLINE : Now.CONNECT;
    }

    /** How a switch whose connection failed ends. */
    enum Failed {
        /** The screen is gone or paused, or another pick came since: nothing shows. */
        DROPPED,
        /** The machine answered and refused the terminal: the screen stays where it is and says so. */
        REFUSED,
        /** Unreachable: shown from its cache, and the monitor keeps trying it. */
        OFFLINE
    }

    static Failed failed(boolean gone, boolean stale, Throwable failure) {
        if (gone || stale) return Failed.DROPPED;
        return failure instanceof HostLanding.Refused ? Failed.REFUSED : Failed.OFFLINE;
    }

    /** The one pick waiting for a switch to settle. */
    static final class Queue {
        private HostPick waiting;

        /** Keeps {@code pick}; the one it replaces is dropped (Wolf picked again). */
        void keep(HostPick pick) {
            waiting = pick;
        }

        /** The waiting pick, once: null when there is none. */
        HostPick take() {
            HostPick out = waiting;
            waiting = null;
            return out;
        }

        boolean waiting() {
            return waiting != null;
        }
    }

    /** What the screen says while it waits: "Still switching to server · then laptop". */
    static String note(String switchingToName, String nextName) {
        String to = switchingToName == null || switchingToName.isEmpty() ? "another computer" : switchingToName;
        return "Still switching to " + to + (nextName == null || nextName.isEmpty() || nextName.equals(to) ? "…" : " · then " + nextName);
    }
}
