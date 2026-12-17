package dev.herdr.android.composer;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The coding agent in a pane, as the native session detects it (the daemon's {@code status.app},
 * then the {@code agent.kind} label, then the program after {@code aswap run}) and writes into
 * each pane of its view: {@code provider}, its {@code send_now} key and its {@code prompt} kind.
 * The native side owns how a message is submitted (rust/src/provider.rs); the phone only reads
 * these fields, never the label or the program name.
 */
public final class PaneProvider {
    /** The agents the native side tells apart; {@link #SHELL} for any other program. */
    public enum Name {
        CLAUDE_CODE("claude-code"),
        CODEX("codex"),
        GEMINI("gemini"),
        ANTIGRAVITY("antigravity"),
        SHELL("shell");

        private final String wire;

        Name(String wire) {
            this.wire = wire;
        }

        static Name of(String wire) {
            for (Name name : values()) if (name.wire.equals(wire)) return name;
            return SHELL;
        }
    }

    /** A pane the view does not list, or one with no agent. */
    public static final PaneProvider NONE = new PaneProvider(Name.SHELL, "", "other");

    public final Name name;
    /** The key ({@code "ctrl+enter"}, {@code "alt+m"}) that sends a message queued while it works at once; "" for none. */
    public final String sendNow;
    /** Whose prompt the screen shows, for the composer's ghost text: "claude", "codex", "gemini" or "other". */
    public final String prompt;

    private PaneProvider(Name name, String sendNow, String prompt) {
        this.name = name;
        this.sendNow = sendNow;
        this.prompt = prompt;
    }

    /** Pane {@code id} of a view's {@code panes}, or {@link #NONE}. */
    public static PaneProvider of(JSONArray panes, String id) {
        for (int i = 0; panes != null && id != null && i < panes.length(); i++) {
            JSONObject pane = panes.optJSONObject(i);
            if (pane != null && id.equals(pane.optString("id"))) return of(pane);
        }
        return NONE;
    }

    public static PaneProvider of(JSONObject pane) {
        if (pane == null) return NONE;
        return new PaneProvider(Name.of(pane.optString("provider", "")), pane.optString("send_now", ""),
                pane.optString("prompt", "other"));
    }

    /** The input command that presses {@link #sendNow}, or null when this agent has none. */
    public String sendNowCommand() {
        if (sendNow.isEmpty()) return null;
        try {
            return new JSONObject().put("type", "keys").put("keys", new JSONArray().put(sendNow)).toString();
        } catch (org.json.JSONException impossible) {
            return null;
        }
    }

    /**
     * A second Enter right after the first, on a pane reporting {@code status}: the command that
     * presses the send-now key while it works, or null (it is an Enter like any other).
     */
    public String sendNowWhile(String status) {
        return "working".equals(status) ? sendNowCommand() : null;
    }

    /**
     * The kind the native question-dialog reader takes: Claude Code's, Codex's or Gemini's dialogs,
     * or "other" (Antigravity's are not modelled; any program may draw a numbered list).
     */
    public String dialogKind() {
        switch (name) {
            case CLAUDE_CODE: return "claude";
            case CODEX: return "codex";
            case GEMINI: return "gemini";
            default: return "other";
        }
    }
}
