package dev.herdr.android.composer;

/**
 * The pane a draft belongs to, as the composer's snapshot had it: its computer, its pane, and
 * the connection (generation) it was read on. Send and Enter carry it from the tap to the
 * write, so a pane picked or attached in between can never take what was typed for this one:
 * a held message goes into this pane's lane, and live input is written only while the core
 * still has this very pane attached on the same connection.
 */
public final class InputOwner {
    public final String host;
    public final String pane;
    public final long generation;

    public InputOwner(String host, String pane, long generation) {
        this.host = host == null ? "" : host;
        this.pane = pane == null ? "" : pane;
        this.generation = generation;
    }

    /** Whether live input for this pane may be written now, on connection {@code generation}. */
    public boolean mayWrite(long generation, String attachedPane) {
        return !pane.isEmpty() && this.generation == generation && pane.equals(attachedPane);
    }

    /** Whether a message for this pane may be held through a connection to {@code hostId}. */
    public boolean sameComputer(String hostId) {
        return host.equals(hostId == null ? "" : hostId);
    }
}
