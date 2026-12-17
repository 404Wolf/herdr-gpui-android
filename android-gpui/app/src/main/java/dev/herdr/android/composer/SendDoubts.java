package dev.herdr.android.composer;

import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Drafts that may already have been sent: a live Send whose write's outcome is unknown (it may
 * have left, or sit unsent in the pane's input box), or one the app stopped while it was being
 * written. The draft stays, so its words are never lost, and this record keeps a normal Send of
 * those exact words from typing them a second time: the Send asks first, and only its explicit
 * "Send again" sends them, as a new attempt. Keyed by the draft's owner (computer and pane) and
 * its exact text. Pure: the caller stores {@link #encode()}.
 */
public final class SendDoubts {
    /** The most kept; the oldest goes first. */
    public static final int MAX = 16;

    private static final class Doubt {
        final String owner, text;
        final long since;

        Doubt(String owner, String text, long since) {
            this.owner = owner;
            this.text = text;
            this.since = since;
        }
    }

    private final List<Doubt> doubts = new ArrayList<>();

    /** {@code text}, the draft of {@code owner}, may have been sent at {@code nowMs}. */
    public void add(String owner, String text, long nowMs) {
        remove(owner, text);
        doubts.add(new Doubt(owner, text, nowMs));
        while (doubts.size() > MAX) doubts.remove(0);
    }

    /** Whether {@code text} for {@code owner} may already have been sent. */
    public boolean doubtful(String owner, String text) {
        for (Doubt d : doubts) if (d.owner.equals(owner) && d.text.equals(text)) return true;
        return false;
    }

    /** It went after all, or was discarded: no longer in doubt. True when it was. */
    public boolean remove(String owner, String text) {
        return doubts.removeIf(d -> d.owner.equals(owner) && d.text.equals(text));
    }

    public String encode() {
        JSONArray array = new JSONArray();
        try {
            for (Doubt d : doubts) array.put(new JSONObject().put("owner", d.owner).put("text", d.text).put("since", d.since));
        } catch (JSONException impossible) {
            return "[]";
        }
        return array.toString();
    }

    /** The doubts {@link #encode()} stored; none for anything unreadable. */
    public static SendDoubts decode(String stored) {
        SendDoubts all = new SendDoubts();
        if (stored == null || stored.isEmpty()) return all;
        try {
            JSONArray array = new JSONArray(stored);
            for (int i = 0; i < array.length() && all.doubts.size() < MAX; i++) {
                JSONObject d = array.optJSONObject(i);
                if (d == null) continue;
                all.doubts.add(new Doubt(d.optString("owner", ""), d.optString("text", ""), d.optLong("since", 0)));
            }
        } catch (JSONException unreadable) {
            return new SendDoubts();
        }
        return all;
    }
}
