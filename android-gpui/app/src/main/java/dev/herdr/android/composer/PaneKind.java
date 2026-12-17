package dev.herdr.android.composer;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import org.json.JSONObject;

/**
 * What runs in the pane on screen, as far as its row in the core's pane list proves it. An agent
 * the native view detects ({@link PaneProvider}: the daemon's {@code status.app}, the foreground
 * process, the label) or an agent label proves an agent. A shell needs positive evidence: a label
 * naming a shell, or no agent label with a shell as the foreground program. A missing label alone
 * proves nothing, since an agent's label is cleared and set again around its sessions.
 */
public enum PaneKind {
    /** The row names a detected agent ({@code provider}) or carries an agent label ({@code agent.kind}: claude, codex, ...). */
    AGENT,
    /** A label naming a shell, or no agent label and a shell as the foreground program; or a raw SSH shell. */
    SHELL,
    /**
     * No agent label, and the foreground program is something else or is not reported (an
     * older core): an agent between its sessions, one not started yet, or another program.
     */
    UNLABELLED,
    /** No row: the list is missing, or does not name the pane yet. */
    UNKNOWN;

    private static final Set<String> SHELLS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "shell", "sh", "bash", "zsh", "fish", "nu", "dash", "ksh", "tcsh", "csh")));

    /** The pane's row as the core's list gives it ({@code provider}, {@code kind}, {@code program}); null: no row. */
    public static PaneKind of(JSONObject row) {
        if (row == null) return UNKNOWN;
        if (PaneProvider.of(row).isAgent()) return AGENT;
        String label = row.optString("kind", "").toLowerCase(Locale.ROOT);
        if (isAgentLabel(label)) return AGENT;
        return SHELLS.contains(label) || SHELLS.contains(programName(row.optString("program", "")))
                ? SHELL : UNLABELLED;
    }

    /** Whether an {@code agent.kind} label (lowercase) names an agent: set, and not a shell's name. */
    public static boolean isAgentLabel(String label) {
        return label != null && !label.isEmpty() && !SHELLS.contains(label);
    }

    /** A process name as a shell's would read: a login shell's "-zsh" or a path's last part, lowercase. */
    private static String programName(String program) {
        String name = program.substring(program.lastIndexOf('/') + 1);
        if (name.startsWith("-")) name = name.substring(1);
        return name.toLowerCase(Locale.ROOT);
    }
}
