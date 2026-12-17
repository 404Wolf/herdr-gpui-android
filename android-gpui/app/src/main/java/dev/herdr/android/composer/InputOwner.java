package dev.herdr.android.composer;

/**
 * Where a tap on Send or Enter typed for: the draft's computer and pane, and, when that pane was
 * the one attached at the tap, the connection (generation) and the core's attach of it. Read
 * once at the tap and carried to the write, so a pane picked or attached in between can never
 * take what was typed for this one: a held message goes into this pane's lane, and live input
 * is written only on this very attach (the native side checks it again under the lock its
 * write takes).
 */
public final class InputOwner {
    public final String host;
    public final String pane;
    public final long generation;
    /** The core's attach of {@link #pane} at the tap; 0: it was not the pane attached then. */
    public final long attach;

    public InputOwner(String host, String pane, long generation, long attach) {
        this.host = host == null ? "" : host;
        this.pane = pane == null ? "" : pane;
        this.generation = generation;
        this.attach = attach;
    }

    /** The pane was attached at the tap: live input may be written for it. */
    public boolean attached() {
        return attach > 0 && !pane.isEmpty();
    }

    /** Whether a message for this pane may be held through a connection to {@code hostId}. */
    public boolean sameComputer(String hostId) {
        return host.equals(hostId == null ? "" : hostId);
    }

    /**
     * Whether this pane is still live as it was at the tap: the same computer and connection,
     * and the core still has the same attach of it ({@code attachedPane}, {@code attach}).
     */
    public boolean liveOn(String hostId, long generation, String attachedPane, long attach) {
        return attached() && sameComputer(hostId) && this.generation == generation
                && pane.equals(attachedPane) && this.attach == attach;
    }
}
