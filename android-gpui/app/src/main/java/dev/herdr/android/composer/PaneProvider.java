package dev.herdr.android.composer;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The coding agent in a pane, as the native session detects it and writes into each pane of its
 * view: {@code provider}, the key that {@code submit}s to it, its {@code send_now} key and its
 * {@code prompt} kind. When the daemon's {@code status.app}, the foreground process, the
 * {@code agent.kind} label and the launch argv disagree, the native side decides, in that order
 * (rust/src/provider.rs, {@code Provider::detect}); the phone reads only these fields.
 */
public final class PaneProvider {
    /** The agents the native side tells apart; {@link #SHELL} for any other program. */
    public enum Name {
        CLAUDE_CODE("claude-code"),
        CODEX("codex"),
        GEMINI("gemini"),
        ANTIGRAVITY("antigravity"),
        SHELL("shell");

        /** Its name in the view. */
        public final String wire;

        Name(String wire) {
            this.wire = wire;
        }

        static Name of(String wire) {
            for (Name name : values()) if (name.wire.equals(wire)) return name;
            return SHELL;
        }
    }

    /** A pane the view does not list, or one with no agent. */
    public static final PaneProvider NONE = new PaneProvider(Name.SHELL, "enter", "", "other");

    public final Name name;
    /** The key that submits what its prompt holds, whatever its mode: "enter", or Antigravity's "ctrl+enter". */
    public final String submit;
    /** The key ({@code "ctrl+enter"}, {@code "alt+m"}) that sends a message queued while it works at once; "" for none. */
    public final String sendNow;
    /** Whose prompt the screen shows, for the composer's ghost text: "claude", "codex", "gemini" or "other". */
    public final String prompt;

    private PaneProvider(Name name, String submit, String sendNow, String prompt) {
        this.name = name;
        this.submit = submit;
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

    /** One pane row of the view; {@link #NONE} for none. */
    public static PaneProvider of(JSONObject pane) {
        if (pane == null) return NONE;
        Name name = Name.of(pane.optString("provider", ""));
        String submit = pane.optString("submit", "");
        return new PaneProvider(name, submit.isEmpty() ? "enter" : submit, pane.optString("send_now", ""),
                pane.optString("prompt", "other"));
    }

    /** Whether an agent runs in it, as far as the native side detects one. */
    public boolean isAgent() {
        return name != Name.SHELL;
    }

    /** The input command that presses {@link #submit}: the composer's Enter button. */
    public String submitCommand() {
        return keys(submit);
    }

    /** The input command that presses {@link #sendNow}, or null when this agent has none. */
    public String sendNowCommand() {
        return sendNow.isEmpty() ? null : keys(sendNow);
    }

    /**
     * The send-now key's name, only while the agent works (with nothing queued, Claude Code and
     * Antigravity have nothing to send at once); null otherwise and when it has none.
     */
    public String sendNowWhile(String status) {
        return "working".equals(status) && !sendNow.isEmpty() ? sendNow : null;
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

    private static String keys(String key) {
        try {
            return new JSONObject().put("type", "keys").put("keys", new JSONArray().put(key)).toString();
        } catch (org.json.JSONException impossible) {
            return null;
        }
    }
}
