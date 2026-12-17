package dev.herdr.android.composer;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * What the bottom of the terminal screen offers for input: the composer's quick buttons
 * (type, talk, send, ...) for an agent, or a shell's Ctrl, Esc, Tab and arrow keys.
 *
 * <p>Ctrl and Esc are almost never wanted while typing to an agent, and a pane's kind is
 * often briefly unknown: on a reconnect or an offline stand-in the pane list is missing,
 * and the pane on screen can run ahead of the list. So typing in the composer always keeps
 * the quick buttons, an unknown kind keeps the last answer for the same pane, and only a
 * pane the list names as a shell (now, or last for the same pane) gets the shell's keys.
 */
public final class BarLayout {
    private BarLayout() {}

    /** What runs in the pane on screen, as the pane list says. */
    public enum Kind {
        /** The list labels it with an agent (claude, codex, ...). */
        AGENT,
        /** The list names it without an agent label, or with a shell's name. */
        SHELL,
        /** The list is missing or does not name the pane yet. */
        UNKNOWN;

        private static final Set<String> SHELLS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
                "shell", "sh", "bash", "zsh", "fish", "nu", "dash", "ksh", "tcsh", "csh")));

        /** A pane the list names, by its {@code agent.kind} label (lowercase; null or "" when unlabelled). */
        public static Kind listed(String label) {
            return label == null || label.isEmpty() || SHELLS.contains(label) ? SHELL : AGENT;
        }
    }

    /** The input at the bottom right. */
    public enum Cluster {
        /** The composer's quick buttons over the terminal; no bar takes terminal rows. */
        QUICK,
        /** The shell's bar: pinned controls, Ctrl, Esc and the other keys, Enter. */
        SHELL_KEYS,
        /** Neither, until the pane list says what the pane runs. */
        NONE
    }

    /** Everything the decision reads. */
    public static final class In {
        final Kind kind;
        Kind lastKnownSamePane = Kind.UNKNOWN;
        boolean composerTyping;
        boolean keysToggled;
        boolean covered;
        boolean deckRoom;

        public In(Kind kind) {
            this.kind = kind;
        }

        /** The last kind the list gave for this same pane (UNKNOWN: none yet). */
        public In lastKnownSamePane(Kind value) { lastKnownSamePane = value; return this; }

        /** The keyboard is up, typing into the composer's draft. */
        public In composerTyping(boolean value) { composerTyping = value; return this; }

        /** The user opened the keys' strip (a long press on send, a swipe up). */
        public In keysToggled(boolean value) { keysToggled = value; return this; }

        /** Something (the file page) lies over the terminal. */
        public In covered(boolean value) { covered = value; return this; }

        /** A tabletop fold leaves room for the key deck under it. */
        public In deckRoom(boolean value) { deckRoom = value; return this; }
    }

    /** What shows. */
    public static final class Out {
        public final Cluster cluster;
        /** The keys' strip floats over an agent's terminal. */
        public final boolean keysStrip;
        /** Tabletop: the keys sit on a deck below the fold. */
        public final boolean keyDeck;

        Out(Cluster cluster, boolean keysStrip, boolean keyDeck) {
            this.cluster = cluster;
            this.keysStrip = keysStrip;
            this.keyDeck = keyDeck;
        }

        @Override public boolean equals(Object other) {
            if (!(other instanceof Out)) return false;
            Out that = (Out) other;
            return cluster == that.cluster && keysStrip == that.keysStrip && keyDeck == that.keyDeck;
        }

        @Override public int hashCode() {
            return (cluster.hashCode() * 31 + (keysStrip ? 1 : 0)) * 31 + (keyDeck ? 1 : 0);
        }

        @Override public String toString() {
            return cluster + (keysStrip ? " +strip" : "") + (keyDeck ? " +deck" : "");
        }
    }

    public static Out of(In in) {
        Cluster cluster = cluster(in);
        boolean strip = cluster == Cluster.QUICK && in.keysToggled && !in.covered;
        return new Out(cluster, strip, in.deckRoom && !in.composerTyping);
    }

    private static Cluster cluster(In in) {
        if (in.composerTyping) return Cluster.QUICK;
        switch (in.kind == Kind.UNKNOWN ? in.lastKnownSamePane : in.kind) {
            case AGENT: return Cluster.QUICK;
            case SHELL: return Cluster.SHELL_KEYS;
            default: return Cluster.NONE;
        }
    }
}
