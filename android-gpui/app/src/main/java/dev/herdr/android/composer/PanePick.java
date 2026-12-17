package dev.herdr.android.composer;

/**
 * A pane pick queued with the core, and the pane the core has attached. The pick is what the
 * app shows and navigates to at once; input goes to the attached pane until the core reaches
 * the pick, since that one is still drawn and is the one keys reach. A pick the core refuses
 * lapses after {@link #WAIT_MS} and the core's own pane is shown again, also when the core's
 * reply says nothing changed ({@link #due}).
 *
 * <p>Not thread-safe: the connection's lock guards it, and {@link #target} is read under that
 * lock with the pane list it goes with.
 */
public final class PanePick {
    /** How long a pick waits for the core before its own pane wins again. */
    public static final long WAIT_MS = 4000;

    /** Where input goes now: a pane, and whether it is the one the core attached. */
    public static final class Target {
        public final String pane;
        public final boolean attached;

        Target(String pane, boolean attached) {
            this.pane = pane;
            this.attached = attached;
        }
    }

    private String pending = "";
    private long until;
    private String attached = "";

    /** A pick sent to the core at {@code now} (uptime ms). */
    public void ask(String pane, long now) {
        pending = pane == null ? "" : pane;
        until = now + WAIT_MS;
    }

    /** A pane shown with no session: nothing waits on the core. */
    public void drop() {
        pending = "";
    }

    /**
     * Whether a reply that says nothing moved must still be read in full: a pick waits, and the
     * core reached it or the wait is over.
     */
    public boolean due(String corePane, long now) {
        return !pending.isEmpty() && (now >= until || pending.equals(corePane));
    }

    /**
     * One full reply: the core's focused pane ("" for none), and whether the session is ready
     * (that pane attached). Returns the pane to show: the core's, unless a pick still waits for
     * the core to reach it.
     */
    public String polled(String shown, String corePane, boolean ready, long now) {
        String core = corePane == null ? "" : corePane;
        if (ready) attached = core;
        if (!pending.isEmpty()) {
            if (now < until && !(ready && core.equals(pending))) return shown;
            pending = "";
        }
        return core.isEmpty() ? shown : core;
    }

    /** Where input goes, with {@code shown} the pane on screen: the attached one while a pick waits. */
    public Target target(String shown) {
        String pane = !pending.isEmpty() && !attached.isEmpty() ? attached : shown == null ? "" : shown;
        return new Target(pane, !pane.isEmpty() && pane.equals(attached));
    }

    /** The pane the core last attached; "" before the first ready reply. */
    public String attached() {
        return attached;
    }
}
