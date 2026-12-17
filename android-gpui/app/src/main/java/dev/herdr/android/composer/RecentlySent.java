package dev.herdr.android.composer;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * A quiet trace of what the phone sent in the last {@link #KEEP_MS}: each message that left
 * (herdr-core read it, or the companion took it), its text, where it went and when. A send that
 * went is a success and clears its draft; the trace is the way back to its words should the
 * pane not show them (herdr-core can drop a retired viewer's input unseen). Nothing on screen
 * shows it and nothing warns: it is opened from the menu. Pure: the caller stores
 * {@link #encode()}.
 */
public final class RecentlySent {
    /** How long a sent message is kept. */
    public static final long KEEP_MS = 10 * 60_000;
    /** The most kept, newest first. */
    public static final int MAX = 20;

    /** One sent message. */
    public static final class Entry {
        public final String text;
        /** Where it went, in words (the pane's label or id). */
        public final String where;
        /** When it went (wall-clock ms). */
        public final long at;

        Entry(String text, String where, long at) {
            this.text = text;
            this.where = where == null ? "" : where;
            this.at = at;
        }
    }

    private final List<Entry> entries = new ArrayList<>();

    /** {@code text} went to {@code where} at {@code nowMs}. */
    public void add(String text, String where, long nowMs) {
        if (text == null || text.isEmpty()) return;
        entries.add(0, new Entry(text, where, nowMs));
        while (entries.size() > MAX) entries.remove(entries.size() - 1);
    }

    /** What went in the last {@link #KEEP_MS} before {@code nowMs}, newest first. */
    public List<Entry> recent(long nowMs) {
        List<Entry> recent = new ArrayList<>();
        for (Entry e : entries) if (e.at <= nowMs && nowMs - e.at < KEEP_MS) recent.add(e);
        return Collections.unmodifiableList(recent);
    }

    /** Drops what is older than {@link #KEEP_MS}; true when anything went. */
    public boolean purge(long nowMs) {
        return entries.removeIf(e -> e.at > nowMs || nowMs - e.at >= KEEP_MS);
    }

    public String encode() {
        JSONArray array = new JSONArray();
        try {
            for (Entry e : entries) array.put(new JSONObject().put("text", e.text).put("where", e.where).put("at", e.at));
        } catch (JSONException impossible) {
            return "[]";
        }
        return array.toString();
    }

    /** The trace {@link #encode()} stored; empty for anything unreadable. */
    public static RecentlySent decode(String stored) {
        RecentlySent trace = new RecentlySent();
        if (stored == null || stored.isEmpty()) return trace;
        try {
            JSONArray array = new JSONArray(stored);
            for (int i = 0; i < array.length() && trace.entries.size() < MAX; i++) {
                JSONObject e = array.optJSONObject(i);
                if (e == null || e.optString("text", "").isEmpty()) continue;
                trace.entries.add(new Entry(e.optString("text"), e.optString("where", ""), e.optLong("at", 0)));
            }
        } catch (JSONException unreadable) {
            return new RecentlySent();
        }
        return trace;
    }
}
