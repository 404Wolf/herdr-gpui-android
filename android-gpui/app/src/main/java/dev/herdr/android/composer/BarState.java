package dev.herdr.android.composer;

/**
 * Which input the composer offers ({@link BarLayout}), from what the pane list says the pane
 * runs, what it proved last for the same pane, typing, and the keys' strip. The composer
 * (ComposerBar) owns one and does the views and the keyboard; this owns the decisions.
 *
 * <p>Ctrl and Esc are almost never wanted while typing to an agent, and the pane's kind is
 * often briefly unproven: the list is missing on a reconnect or an offline stand-in, the pane
 * picked runs ahead of the core's attach, and an agent's label is cleared and set again around
 * its sessions. So typing in the composer always keeps the quick buttons, an unproven kind
 * keeps the last proven one for the same pane, and only a shell proven on the pane the core
 * attached, from this connection's own list, ends typing.
 */
public final class BarState {
    /**
     * What the activity saw of the pane on screen: its kind, the core's boot id (empty until
     * this connection's first ready poll), and whether it is proof: the core attached this very
     * pane, and the row is from this connection's own list (not one inherited or cached).
     */
    public static final class Seen {
        final PaneKind kind;
        final String boot;
        final boolean confirmed;

        public Seen(PaneKind kind, String boot, boolean confirmed) {
            this.kind = kind;
            this.boot = boot == null ? "" : boot;
            this.confirmed = confirmed;
        }
    }

    private String host = "";
    private String revision = "";
    /** The core's boot the proven kind belongs to; empty: not known yet. */
    private String boot = "";
    private String pane = "";
    private PaneKind kind = PaneKind.UNKNOWN;
    /** The last kind proven for this pane (AGENT or SHELL), else UNKNOWN. */
    private PaneKind proven = PaneKind.UNKNOWN;
    private boolean typing;
    private boolean keysToggled;
    private boolean covered;

    /**
     * The pane on screen, or what it runs, changed. A pane id means the same pane only on the
     * same host profile and connection revision, and the same core boot once both are known.
     * True when typing ended here because the pane is proven a shell: the caller puts the
     * keyboard away.
     */
    public boolean pane(String hostId, String connectionRevision, String paneId, Seen seen) {
        String onHost = hostId == null ? "" : hostId;
        String at = connectionRevision == null ? "" : connectionRevision;
        String id = paneId == null ? "" : paneId;
        boolean otherCore = !seen.boot.isEmpty() && !boot.isEmpty() && !seen.boot.equals(boot);
        if (!onHost.equals(host) || !at.equals(revision) || !id.equals(pane) || otherCore) {
            host = onHost;
            revision = at;
            pane = id;
            boot = "";
            proven = PaneKind.UNKNOWN;
            keysToggled = false;
        }
        if (!seen.boot.isEmpty()) boot = seen.boot;
        // An unproven row still shows an agent's composer (offline, its drafts go to the
        // outbox), but never proves a shell.
        kind = seen.confirmed || seen.kind != PaneKind.SHELL ? seen.kind : PaneKind.UNLABELLED;
        if (!seen.confirmed || (seen.kind != PaneKind.AGENT && seen.kind != PaneKind.SHELL)) return false;
        proven = seen.kind;
        return seen.kind == PaneKind.SHELL && stopTyping();
    }

    /** Typing into the draft may start (or goes on): false where the composer is not offered. */
    public boolean startTyping() {
        if (typing) return true;
        if (cluster() != BarLayout.Cluster.QUICK) return false;
        typing = true;
        keysToggled = false;
        return true;
    }

    /** Typing ended; false when it was not on. */
    public boolean stopTyping() {
        if (!typing) return false;
        typing = false;
        keysToggled = false;
        return true;
    }

    /** Opens or closes the keys' strip, only where the quick buttons show. */
    public void toggleKeys() {
        keysToggled = !keysToggled && cluster() == BarLayout.Cluster.QUICK;
    }

    /** Closes the keys' strip (a swipe down on it). */
    public void closeKeys() {
        keysToggled = false;
    }

    /** Something (the file page) lies over the terminal, or no longer does. */
    public void covered(boolean value) {
        covered = value;
    }

    public boolean typing() {
        return typing;
    }

    /** What shows now; {@code deckRoom}: a tabletop fold leaves room for the key deck. */
    public BarLayout layout(boolean deckRoom) {
        BarLayout.Cluster cluster = cluster();
        return new BarLayout(cluster, cluster == BarLayout.Cluster.QUICK && keysToggled && !covered,
                deckRoom && !typing);
    }

    private BarLayout.Cluster cluster() {
        if (typing) return BarLayout.Cluster.QUICK;
        switch (kind) {
            case AGENT:
                return BarLayout.Cluster.QUICK;
            case SHELL:
                return BarLayout.Cluster.SHELL_KEYS;
            case UNLABELLED:
                // Not proof of a shell, but a plain shell on a core that does not report its
                // program keeps its keys, as before.
                return proven == PaneKind.AGENT ? BarLayout.Cluster.QUICK : BarLayout.Cluster.SHELL_KEYS;
            default:
                if (proven == PaneKind.AGENT) return BarLayout.Cluster.QUICK;
                return proven == PaneKind.SHELL ? BarLayout.Cluster.SHELL_KEYS : BarLayout.Cluster.NONE;
        }
    }
}
