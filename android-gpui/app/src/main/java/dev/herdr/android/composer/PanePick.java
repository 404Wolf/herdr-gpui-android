package dev.herdr.android.composer;

/**
 * A pane pick queued with the core, and the pane the core has attached. The pick is what the
 * app shows at once; the composer's bar takes proof only from the attached pane. A pick the
 * core refuses lapses after {@link #WAIT_MS} and the core's own pane is shown again, also when
 * the core's reply says nothing changed ({@link #due}).
 *
 * <p>Not thread-safe: the connection's lock guards it.
 */
public final class PanePick {
    /** How long a pick waits for the core before its own pane wins again. */
    public static final long WAIT_MS = 4000;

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

    /** Whether a pick waits for the core: the pane on screen is not yet the attached one. */
    public boolean waiting() {
        return !pending.isEmpty();
    }

    /** The pane the core last attached; "" before the first ready reply. */
    public String attached() {
        return attached;
    }
}
