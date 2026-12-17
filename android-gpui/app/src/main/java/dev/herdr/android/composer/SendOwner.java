package dev.herdr.android.composer;

/**
 * Who a composer Send or Enter is for: the pane whose draft it came from, read together with
 * that draft at the tap, on the connection (generation) and attach that showed that pane then.
 *
 * <p>The composer rebinds its draft to a new pane on the main thread, after the poll worker has
 * already moved the connection on: in between, the draft on screen is one pane's and the
 * connection another's. An owner is only made where both agree ({@link #of}), so a draft's text
 * is never sent with another pane's owner; and its write goes to that owner or is refused
 * ({@link #writesTo}), with the draft kept.
 */
public final class SendOwner {
    public final String host, revision, pane;
    public final long generation, attach;

    private SendOwner(String host, String revision, String pane, long generation, long attach) {
        this.host = host;
        this.revision = revision;
        this.pane = pane;
        this.generation = generation;
        this.attach = attach;
    }

    /**
     * The owner of the draft of {@code draftPane} (on {@code draftHost}, profile revision
     * {@code draftRevision}) while the connection {@code generation} shows {@code pane} of
     * {@code host} at {@code revision}, attached as {@code attach}; null when the connection
     * shows another pane than the draft's (the composer has not caught up yet), or none.
     */
    public static SendOwner of(String draftHost, String draftRevision, String draftPane,
            String host, String revision, String pane, long generation, long attach) {
        if (generation <= 0) return null;
        SendOwner owner = new SendOwner(clean(host), clean(revision), clean(pane), generation, Math.max(0, attach));
        return owner.ownsDraft(draftHost, draftRevision, draftPane) ? owner : null;
    }

    /** Whether the draft of {@code pane} (on {@code host} at {@code revision}) is this owner's. */
    public boolean ownsDraft(String host, String revision, String pane) {
        return this.host.equals(clean(host)) && this.revision.equals(clean(revision)) && this.pane.equals(clean(pane));
    }

    /**
     * Whether a write now, to the connection {@code generation} showing {@code pane} of
     * {@code host} at {@code revision} attached as {@code attach}, reaches this owner: the same
     * pane on the same connection and attach. Anything else (a reconnect, a re-attach, another
     * pane) is refused, and the draft stays.
     */
    public boolean writesTo(String host, String revision, String pane, long generation, long attach) {
        return generation == this.generation && attach == this.attach && ownsDraft(host, revision, pane);
    }

    private static String clean(String value) {
        return value == null ? "" : value;
    }
}
