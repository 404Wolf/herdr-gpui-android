package dev.herdr.android;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * How often the rail's mirrors of other machines read their lists (factory
 * audit, PR 8, the Java side). With a machine connected and more than one
 * saved, the rail shows only that machine (its picker names the others), so
 * the others are hidden: read every {@link #HIDDEN_MS}, enough for the
 * picker's counts, not every {@link #SHOWN_MS}; and a hidden machine's change
 * never rebuilds the rail. Pure.
 */
final class HostSampling {
    private HostSampling() { }

    static final long SHOWN_MS = 3_000, HIDDEN_MS = 20_000;

    /** The rail shows only the machine on screen (the picker names the rest). */
    static boolean onlyCurrent(String currentHostId, boolean connected, int savedHosts) {
        return currentHostId != null && connected && savedHosts > 1;
    }

    /** Whether {@code hostId}'s rows are on the rail now. */
    static boolean shown(String hostId, String currentHostId, boolean connected, int savedHosts) {
        return !onlyCurrent(currentHostId, connected, savedHosts) || hostId.equals(currentHostId);
    }

    /** The wait before a mirror's next read. */
    static long every(boolean shown) {
        return shown ? SHOWN_MS : HIDDEN_MS;
    }

    /**
     * When a mirror reads next: {@code shown}'s interval from {@code now}, half a second early so
     * the sampler's own tick never makes it skip a turn.
     */
    static long nextPoll(long now, boolean shown) {
        return now + every(shown) - 500;
    }

    /** A mirror's poll reply, read. */
    static final class Reply {
        enum Kind {
            /** Nothing changed since the revision asked about: the machine answered. */
            UNCHANGED,
            /** The machine's session closed. */
            CLOSED,
            /** A new list of the machine's terminals. */
            LISTED,
            /** No terminals listed: the mirror keeps what it had. */
            EMPTY
        }

        final Kind kind;
        /** LISTED: the machine's lists and their revision. */
        final JSONArray panes, workspaces, tabs;
        final long revision;
        /** LISTED: its projects.order, or null when the poll had none. */
        final JSONObject order;

        private Reply(Kind kind, JSONArray panes, JSONArray workspaces, JSONArray tabs, long revision, JSONObject order) {
            this.kind = kind;
            this.panes = panes;
            this.workspaces = workspaces;
            this.tabs = tabs;
            this.revision = revision;
            this.order = order;
        }

        static Reply read(JSONObject state) {
            if (state.optBoolean("unchanged", false)) return new Reply(Kind.UNCHANGED, null, null, null, 0, null);
            if ("closed".equals(state.optString("state"))) return new Reply(Kind.CLOSED, null, null, null, 0, null);
            JSONArray panes = state.optJSONArray("panes");
            if (panes == null || panes.length() == 0) return new Reply(Kind.EMPTY, null, null, null, 0, null);
            return new Reply(Kind.LISTED, panes, state.optJSONArray("workspaces"), state.optJSONArray("tabs"),
                    state.optLong("token", state.optLong("revision", 0)), FleetTree.orderOf(state));
        }

        /** Only a machine the rail shows rebuilds it; a hidden one's new list waits for its picker. */
        boolean rebuildsRail(boolean shown) {
            return kind == Kind.LISTED && shown;
        }
    }
}
