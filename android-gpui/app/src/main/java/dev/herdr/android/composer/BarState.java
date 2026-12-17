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
 * keeps the last proven one for the same pane, and only proof on the pane the core attached,
 * from this connection's own list, ends typing: of a shell on the pane typing began on, or,
 * on another pane, a row that is not an agent's (typing does not follow a switch to a pane
 * whose row says it is not known to be an agent). An attach whose row has not arrived yet
 * ends nothing: the row decides when it comes.
 */
public final class BarState {
    /**
     * What the activity saw of the pane input goes to: its kind, the core's id (empty until this
     * connection's first ready poll), and whether it is proof: the core attached this very pane,
     * and the row is from this connection's own list (not one inherited or cached).
     *
     * <p>The core id is the hello's persistent {@code core.id}, which the wire calls boot_id: a
     * different one is another core, but it stays the same across a daemon restart, so it says
     * nothing of how fresh a list is.
     */
    public static final class Seen {
        final PaneKind kind;
        final String core;
        final boolean confirmed;

        public Seen(PaneKind kind, String core, boolean confirmed) {
            this.kind = kind;
            this.core = core == null ? "" : core;
            this.confirmed = confirmed;
        }
    }

    private String host = "";
    private String revision = "";
    /** The core the proven kind belongs to ({@link Seen#core}); empty: not known yet. */
    private String core = "";
    private String pane = "";
    private PaneKind kind = PaneKind.UNKNOWN;
    /** The last kind proven for this pane (AGENT or SHELL), else UNKNOWN. */
    private PaneKind proven = PaneKind.UNKNOWN;
    private boolean typing;
    /** Typing began on this pane, or went on past proof of it: not a pane switched to while typing. */
    private boolean typedHere;
    private boolean keysToggled;
    private boolean covered;

    /**
     * The pane input goes to, or what it runs, changed. A pane id means the same pane only on
     * the same host profile and connection revision, and the same core once both are known.
     * True when typing ended here: the caller puts the keyboard away.
     */
    public boolean pane(String hostId, String connectionRevision, String paneId, Seen seen) {
        String onHost = hostId == null ? "" : hostId;
        String at = connectionRevision == null ? "" : connectionRevision;
        String id = paneId == null ? "" : paneId;
        boolean otherCore = !seen.core.isEmpty() && !core.isEmpty() && !seen.core.equals(core);
        if (!onHost.equals(host) || !at.equals(revision) || !id.equals(pane) || otherCore) {
            host = onHost;
            revision = at;
            pane = id;
            core = "";
            proven = PaneKind.UNKNOWN;
            typedHere = false;
            keysToggled = false;
        }
        if (!seen.core.isEmpty()) core = seen.core;
        // An unproven row still shows an agent's composer (offline, its drafts go to the
        // outbox), but never proves a shell.
        kind = seen.confirmed || seen.kind != PaneKind.SHELL ? seen.kind : PaneKind.UNLABELLED;
        if (!seen.confirmed) return false;
        if (seen.kind == PaneKind.AGENT || seen.kind == PaneKind.SHELL) proven = seen.kind;
        // Switched to while typing, and attached: a row that is not an agent's says the draft is
        // not for it. No row yet says nothing; the row decides when it comes.
        boolean ends = seen.kind == PaneKind.SHELL || (!typedHere && seen.kind == PaneKind.UNLABELLED);
        if (ends) return stopTyping();
        if (seen.kind == PaneKind.AGENT && typing) typedHere = true;
        return false;
    }

    /** Typing into the draft may start (or goes on): false where the composer is not offered. */
    public boolean startTyping() {
        if (typing) return true;
        if (cluster() != BarLayout.Cluster.QUICK) return false;
        typing = true;
        typedHere = true;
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
