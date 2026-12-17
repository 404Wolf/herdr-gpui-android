package dev.herdr.android.composer;

/**
 * The composer's input mode across pane updates, typing and the keys' strip: what
 * {@link BarLayout} decides from, kept between calls. The composer (ComposerBar) owns one
 * and does the views and the keyboard; this owns only the decisions.
 */
public final class BarState {
    private String host = "";
    private String pane = "";
    private BarLayout.Kind kind = BarLayout.Kind.UNKNOWN;
    /** The last kind the list gave for {@link #pane}: an unknown kind keeps its answer. */
    private BarLayout.Kind lastKnown = BarLayout.Kind.UNKNOWN;
    private boolean typing;
    private boolean keysToggled;
    private boolean covered;

    /**
     * The pane on screen, or what it runs, changed. A pane is the same pane only on the same
     * host. True when typing ended here because the pane is a shell now: the caller puts the
     * keyboard away.
     */
    public boolean pane(String hostId, String paneId, BarLayout.Kind next) {
        String onHost = hostId == null ? "" : hostId;
        String id = paneId == null ? "" : paneId;
        if (!onHost.equals(host) || !id.equals(pane)) {
            host = onHost;
            pane = id;
            lastKnown = BarLayout.Kind.UNKNOWN;
            keysToggled = false;
        }
        kind = next;
        if (next != BarLayout.Kind.UNKNOWN) lastKnown = next;
        return next == BarLayout.Kind.SHELL && stopTyping();
    }

    /** Typing into the draft may start (or goes on): false where the composer is not offered. */
    public boolean startTyping() {
        if (typing) return true;
        if (layout(false).cluster != BarLayout.Cluster.QUICK) return false;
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
        keysToggled = !keysToggled && layout(false).cluster == BarLayout.Cluster.QUICK;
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
    public BarLayout.Out layout(boolean deckRoom) {
        return BarLayout.of(new BarLayout.In(kind).lastKnownSamePane(lastKnown).composerTyping(typing)
                .keysToggled(keysToggled).covered(covered).deckRoom(deckRoom));
    }
}
