package dev.herdr.android.composer;

/**
 * What the bottom of the terminal screen shows for input ({@link BarState#layout}): the
 * composer's quick buttons (type, talk, send, ...) or a shell's Ctrl, Esc, Tab and arrow keys,
 * and where the keys sit otherwise.
 */
public final class BarLayout {
    /** The input at the bottom right. */
    public enum Cluster {
        /** The composer's quick buttons over the terminal; no bar takes terminal rows. */
        QUICK,
        /** The shell's bar: pinned controls, Ctrl, Esc and the other keys, Enter. */
        SHELL_KEYS,
        /** Neither, until the pane list says what the pane runs. */
        NONE
    }

    public final Cluster cluster;
    /** The keys' strip floats over an agent's terminal. */
    public final boolean keysStrip;
    /** Tabletop: the keys sit on a deck below the fold. */
    public final boolean keyDeck;

    BarLayout(Cluster cluster, boolean keysStrip, boolean keyDeck) {
        this.cluster = cluster;
        this.keysStrip = keysStrip;
        this.keyDeck = keyDeck;
    }

    @Override public boolean equals(Object other) {
        if (!(other instanceof BarLayout)) return false;
        BarLayout that = (BarLayout) other;
        return cluster == that.cluster && keysStrip == that.keysStrip && keyDeck == that.keyDeck;
    }

    @Override public int hashCode() {
        return (cluster.hashCode() * 31 + (keysStrip ? 1 : 0)) * 31 + (keyDeck ? 1 : 0);
    }

    @Override public String toString() {
        return cluster + (keysStrip ? " +strip" : "") + (keyDeck ? " +deck" : "");
    }
}
