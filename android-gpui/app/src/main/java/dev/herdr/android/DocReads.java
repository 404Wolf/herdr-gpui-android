package dev.herdr.android;

import java.util.function.BiFunction;
import java.util.function.LongSupplier;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * How the panel reads a file that lives on another machine (Wolf 11-22): through that machine's
 * own mirror session, never the one on screen, and each read is kept with that machine
 * (factory-9zz.12) so the file opens offline from its copy. The readers are what the file page
 * calls, off the UI thread, for the file and for a folder's entries.
 */
final class DocReads {
    /** The name the panel's reads are kept under in RefFiles (only relative names need one). */
    static final String FILES = "panel";
    /** What an entry with no kept copy reads as offline. */
    static final String NOT_SAVED = "{\"queued\":false,\"error\":\"not_saved\"}";

    private DocReads() { }

    /** The terminal a mirror session reads files through: its first pane, or "" when it has none. */
    static String terminal(JSONArray panes) {
        JSONObject first = panes == null ? null : panes.optJSONObject(0);
        return first == null ? "" : first.optString("id", "");
    }

    /**
     * Reads live through {@code read} (the mirror session), keeping each reply under
     * {@code machine}; with no machine (an unbound profile) nothing is kept.
     */
    static BiFunction<String, String, String> live(BiFunction<String, String, String> read, MachineKey machine,
            RefFiles files, LongSupplier clock) {
        return (terminal, path) -> {
            String reply = read.apply(terminal, path);
            if (machine != null && files != null) files.save(machine, FILES, path, reply, clock.getAsLong());
            return reply;
        };
    }

    /**
     * Offline: {@code path}'s copy kept under {@code machine}, and a folder's entries from their
     * own copies; null when there is no copy of {@code path} to open.
     */
    static BiFunction<String, String, String> kept(MachineKey machine, RefFiles files, String path,
            LongSupplier clock) {
        RefFiles.Copy copy = machine == null || files == null ? null : files.open(machine, FILES, path, clock.getAsLong());
        if (copy == null) return null;
        String saved = copy.reply();
        return (terminal, entry) -> {
            if (entry.equals(path)) return saved;
            RefFiles.Copy kept = files.open(machine, FILES, entry, clock.getAsLong());
            return kept == null ? NOT_SAVED : kept.reply();
        };
    }
}
