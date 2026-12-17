package dev.herdr.android;

import java.util.function.UnaryOperator;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * One {@code file.read} through a session. A failure of the session itself (closed, busy: a
 * RemoteError) is a reply saying so, never an exception: a background prefetch has no one to
 * catch it, and the phone crashed in prefetchRefs (11-22) when one escaped. Any thread.
 */
final class FileRead {
    /** The reply when there is no session to read through. */
    static final String NOT_CONNECTED = "{\"queued\":false,\"error\":\"Not connected\"}";

    private FileRead() { }

    /**
     * Reads {@code path} (as {@code terminal} names it) through {@code action}, the session's
     * JSON action; {@code limit} lines when positive, else the whole file.
     */
    static String through(UnaryOperator<String> action, String terminal, String path, int limit) {
        String request;
        try {
            JSONObject read = new JSONObject().put("op", "file.read").put("terminal", terminal).put("path", path);
            if (limit > 0) read.put("limit", limit);
            request = read.toString();
        } catch (JSONException impossible) {
            return "{\"queued\":false}";
        }
        try {
            return action.apply(request);
        } catch (RuntimeException failed) {
            String kind = RemoteError.kindOf(failed);
            return "{\"queued\":false,\"error\":\"" + (kind.isEmpty() ? "failed" : kind) + "\"}";
        }
    }
}
