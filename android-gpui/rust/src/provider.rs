//! Which coding agent runs in a pane, and the keys that submit to it.
//!
//! The phone's own sends end in [`Input::submit`]: the composer
//! (`remote::input`) and held messages (`remote::compose_on`), on the attach
//! on screen. `pane.send` is herdr-core's guarded `terminal.send` alone,
//! which submits with Enter or the key the terminal's template names; where
//! that may not be this key, its answer says the message may wait unsent.
//! The composer's Enter button (`model::Command::Enter`) takes the same key;
//! the phone's send-now keys come from the same table, through the fields
//! [`Provider::view_fields`] writes into the view.
//!
//! # Antigravity's Vim prompt
//!
//! Wolf's `agy` wrapper sets `editorMode = "vim"`. In Vim Insert mode Enter
//! is a newline, and Escape (to Normal mode, where Enter submits) cancels a
//! running turn when the prompt was already in Normal mode, which the phone
//! cannot see reliably. Ctrl+Enter needs no mode at all. Probed on agy 1.5.21,
//! in both the legacy (`CSI 27;5;13~`) and the kitty (`CSI 13;5u`) encoding:
//!
//! | Prompt | Ctrl+Enter |
//! |---|---|
//! | Insert or Normal, idle, text | submits |
//! | Insert or Normal, working, text | queued (the turn keeps running) |
//! | empty, idle | nothing |
//! | empty, working, messages queued | nothing |
//! | after herdr-core's paste and Enter (a newline in Insert) | submits the whole message |
//!
//! So Antigravity gets the paste and Ctrl+Enter: no Escape, no screen read.
//! Its send-now (a queued message into the running turn) is Alt+M.

use crate::agent_history;
use gpui_rio::{KeyPress, ghost::PromptKind};
use serde_json::{Value, json};

/// The coding agent in a pane, or none.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum Provider {
    ClaudeCode,
    Codex,
    Gemini,
    Antigravity,
    /// A shell, or any program that is not one of the agents above.
    Shell,
}

/// A key a send presses after the text.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum Key {
    Enter,
    CtrlEnter,
    AltM,
}

impl Key {
    /// The key's name as the app (`model::valid_key`) and herdr-core's
    /// `terminal.keys` both take it; each encodes it for the program's
    /// current keyboard mode.
    pub(crate) const fn name(self) -> &'static str {
        match self {
            Self::Enter => "enter",
            Self::CtrlEnter => "ctrl+enter",
            Self::AltM => "alt+m",
        }
    }

    /// The key press the phone's own terminal encodes for the program's
    /// keyboard mode (`gpui_rio::Session::key_bytes`).
    pub(crate) fn press(self) -> KeyPress {
        let (key, control, alt) = match self {
            Self::Enter => ("enter", false, false),
            Self::CtrlEnter => ("enter", true, false),
            Self::AltM => ("m", false, true),
        };
        KeyPress {
            key: key.into(),
            control,
            alt,
            shift: false,
            text: (key.len() == 1).then(|| key.into()),
        }
    }
}

/// What a provider's input needs.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) struct Input {
    /// The key that submits what is in the prompt, whatever its mode.
    pub(crate) submit: Key,
    /// The key that sends a message queued while a turn runs at once, on the
    /// then-empty prompt. Codex needs none: its Enter already steers the turn.
    pub(crate) send_now: Option<Key>,
    /// Whose prompt shape the screen shows (the composer's ghost text).
    pub(crate) prompt: PromptKind,
    /// Whose session files hold its conversation.
    pub(crate) history: Option<agent_history::Kind>,
}

const CLAUDE_CODE: Input = Input {
    submit: Key::Enter,
    // Claude Code 2.1.337: "Queued · ctrl+enter to send now"; Enter on the
    // empty prompt does nothing.
    send_now: Some(Key::CtrlEnter),
    prompt: PromptKind::Claude,
    history: Some(agent_history::Kind::Claude),
};
const CODEX: Input = Input {
    submit: Key::Enter,
    send_now: None,
    prompt: PromptKind::Codex,
    history: Some(agent_history::Kind::Codex),
};
const GEMINI: Input = Input {
    submit: Key::Enter,
    send_now: None,
    prompt: PromptKind::Gemini,
    history: None,
};
const ANTIGRAVITY: Input = Input {
    submit: Key::CtrlEnter,
    // "alt+m to send immediately", on its queued messages.
    send_now: Some(Key::AltM),
    // agy draws Claude's prompt box: a full-width rule above and below a `>` line.
    prompt: PromptKind::Claude,
    history: None,
};
const SHELL: Input = Input {
    submit: Key::Enter,
    send_now: None,
    prompt: PromptKind::Other,
    history: None,
};

impl Provider {
    /// For a herdr-core terminal (`terminal.list`'s entries). When the
    /// sources disagree, the most direct report of what runs now wins:
    ///
    /// 1. `status.app`: the running program's own report to the daemon.
    /// 2. The foreground process: its program, or the one after `aswap run`
    ///    (agents run as `aswap run agy`), else its name. A program that names
    ///    no agent (a shell, `node`) says nothing, so the label still counts.
    /// 3. The `agent.kind` label: set when the agent started, and kept after
    ///    it exits, so it may be stale or wrong (a deacon labelled claude
    ///    that runs agy).
    /// 4. The launch argv: what the terminal started, maybe long ago. Only
    ///    when the core reports no foreground at all (an older core): a live
    ///    foreground that names no agent (a shell the agent left behind)
    ///    outweighs it.
    pub(crate) fn detect(terminal: &Value) -> Self {
        fn text(value: &Value) -> Option<&str> {
            value.as_str().filter(|s| !s.is_empty())
        }
        let foreground = &terminal["foreground"];
        let live = text(&foreground["name"]).is_some()
            || foreground["argv"].as_array().is_some_and(|argv| !argv.is_empty());
        text(&terminal["status"]["app"])
            .and_then(Self::named)
            .or_else(|| Self::running(&foreground["argv"]))
            .or_else(|| text(&foreground["name"]).and_then(Self::named))
            .or_else(|| text(&terminal["labels"]["agent.kind"]).and_then(Self::named))
            .or_else(|| (!live).then(|| Self::running(&terminal["argv"])).flatten())
            .unwrap_or(Self::Shell)
    }

    /// The agent `argv` runs: its program, or the one after `aswap run`.
    fn running(argv: &Value) -> Option<Self> {
        let argv = argv.as_array()?;
        let base = |i: usize| argv.get(i)?.as_str()?.rsplit('/').next();
        let program = match base(0)? {
            "aswap" if base(1) == Some("run") => base(2)?,
            program => program,
        };
        Self::named(program)
    }

    /// A name the daemon, a label or a program gives the agent.
    fn named(name: &str) -> Option<Self> {
        Some(match name.to_ascii_lowercase().as_str() {
            "claude" | "claude-code" | "claude code" => Self::ClaudeCode,
            "codex" => Self::Codex,
            "gemini" | "gemini-cli" | "gemini cli" => Self::Gemini,
            "agy" | "antigravity" | "antigravity cli" => Self::Antigravity,
            _ => return None,
        })
    }

    /// Its name in the phone's view (the pane's `provider`).
    pub(crate) const fn name(self) -> &'static str {
        match self {
            Self::ClaudeCode => "claude-code",
            Self::Codex => "codex",
            Self::Gemini => "gemini",
            Self::Antigravity => "antigravity",
            Self::Shell => "shell",
        }
    }

    /// From its [`Self::name`] in the view.
    pub(crate) fn parse(name: &str) -> Option<Self> {
        [Self::ClaudeCode, Self::Codex, Self::Gemini, Self::Antigravity, Self::Shell]
            .into_iter()
            .find(|provider| provider.name() == name)
    }

    pub(crate) const fn input(self) -> &'static Input {
        match self {
            Self::ClaudeCode => &CLAUDE_CODE,
            Self::Codex => &CODEX,
            Self::Gemini => &GEMINI,
            Self::Antigravity => &ANTIGRAVITY,
            Self::Shell => &SHELL,
        }
    }

    /// A pane's fields in the phone's view, for the Java side.
    pub(crate) fn view_fields(self) -> Value {
        let input = self.input();
        let prompt = match input.prompt {
            PromptKind::Claude => "claude",
            PromptKind::Codex => "codex",
            PromptKind::Gemini => "gemini",
            PromptKind::Other => "other",
        };
        json!({
            "provider": self.name(),
            "send_now": input.send_now.map_or("", Key::name),
            "prompt": prompt,
            "history": input.history.map_or("", agent_history::Kind::name),
        })
    }

    /// The pane `id` of `view` (the session's view and its `panes`); a
    /// shell when the view does not list it.
    pub(crate) fn of_pane(view: &Value, id: &Value) -> Self {
        view["panes"]
            .as_array()
            .and_then(|panes| panes.iter().find(|pane| !id.is_null() && pane["id"] == *id))
            .and_then(|pane| pane["provider"].as_str())
            .and_then(Self::parse)
            .unwrap_or(Self::Shell)
    }

    /// The focused pane of `view`.
    pub(crate) fn for_view(view: &Value) -> Self {
        Self::of_pane(view, &view["pane_id"])
    }
}

#[cfg(test)]
mod tests {
    #![allow(clippy::unwrap_used)]
    use super::*;

    fn terminal(app: &str, foreground: Value, label: &str, argv: Value) -> Value {
        json!({
            "status": {"app": app, "state": "idle"},
            "foreground": foreground,
            "labels": {"agent.kind": label},
            "argv": argv,
        })
    }

    #[test]
    fn the_most_direct_report_of_what_runs_now_names_the_provider() {
        use Provider::*;
        let aswap_agy = json!({"name": "aswap", "argv": ["/nix/store/x-aswap/bin/aswap", "run", "agy"]});
        let zsh = json!({"name": "zsh", "argv": ["zsh"]});
        let node = json!({"name": "node", "argv": ["node", "/opt/gemini/cli.js"]});
        let rows = [
            // status.app beats everything: the deacon labelled claude that is agy.
            ("status.app over a stale label", terminal("antigravity", zsh.clone(), "claude", json!(["claude"])), Antigravity),
            ("status.app alone", terminal("claude-code", json!({}), "", json!([])), ClaudeCode),
            ("status.app codex", terminal("codex", json!({}), "", json!([])), Codex),
            ("status.app gemini", terminal("gemini", json!({}), "", json!([])), Gemini),
            // No status: the foreground beats the label it may have outlived.
            ("aswap run agy over a claude label", terminal("", aswap_agy.clone(), "claude", json!([])), Antigravity),
            ("aswap run codex --auto", terminal("", json!({"argv": ["aswap", "run", "codex", "--auto"]}), "", json!([])), Codex),
            ("the program itself", terminal("", json!({"argv": ["/usr/bin/claude", "--model", "opus"]}), "", json!([])), ClaudeCode),
            ("the foreground name without argv", terminal("", json!({"name": "agy"}), "", json!([])), Antigravity),
            ("an unknown app does not hide the foreground", terminal("vim", aswap_agy, "", json!([])), Antigravity),
            // A foreground that names no agent leaves the label.
            ("a shell in front: the label", terminal("", zsh.clone(), "codex", json!([])), Codex),
            ("node in front: the label", terminal("", node, "gemini", json!([])), Gemini),
            ("label, any case", terminal("", json!({}), "Claude", json!([])), ClaudeCode),
            ("label agy", terminal("", json!({}), "agy", json!([])), Antigravity),
            // What the terminal was started with, only with no live foreground at all.
            ("the launch argv without a foreground", terminal("", json!(null), "", json!(["aswap", "run", "agy"])), Antigravity),
            ("an empty foreground is none", terminal("", json!({"argv": []}), "", json!(["agy"])), Antigravity),
            ("a live shell outweighs the launch argv", terminal("", zsh.clone(), "", json!(["aswap", "run", "agy"])), Shell),
            ("aswap login is no agent", terminal("", json!({"argv": ["aswap", "login"]}), "", json!([])), Shell),
            ("a plain shell", terminal("", zsh, "", json!(["zsh"])), Shell),
            ("nothing at all", json!({}), Shell),
        ];
        for (why, terminal, provider) in rows {
            assert_eq!(Provider::detect(&terminal), provider, "{why}");
            assert_eq!(Provider::parse(provider.name()), Some(provider));
        }
        assert_eq!(Provider::parse("claude"), None, "only the view's own names parse");
    }

    #[test]
    fn each_provider_has_its_input() {
        use agent_history::Kind;
        let table = [
            (Provider::ClaudeCode, Key::Enter, Some(Key::CtrlEnter), PromptKind::Claude, Some(Kind::Claude)),
            (Provider::Codex, Key::Enter, None, PromptKind::Codex, Some(Kind::Codex)),
            (Provider::Gemini, Key::Enter, None, PromptKind::Gemini, None),
            (Provider::Antigravity, Key::CtrlEnter, Some(Key::AltM), PromptKind::Claude, None),
            (Provider::Shell, Key::Enter, None, PromptKind::Other, None),
        ];
        for (provider, submit, send_now, prompt, history) in table {
            assert_eq!(*provider.input(), Input { submit, send_now, prompt, history }, "{provider:?}");
        }
        for key in [Key::Enter, Key::CtrlEnter, Key::AltM] {
            assert!(crate::model::valid_key(key.name()), "{key:?}");
        }
        assert_eq!(
            Provider::Antigravity.view_fields(),
            json!({"provider":"antigravity","send_now":"alt+m","prompt":"claude","history":""})
        );
        assert_eq!(
            Provider::ClaudeCode.view_fields(),
            json!({"provider":"claude-code","send_now":"ctrl+enter","prompt":"claude","history":"claude"})
        );
        assert_eq!(
            Provider::Shell.view_fields(),
            json!({"provider":"shell","send_now":"","prompt":"other","history":""})
        );
    }

    #[test]
    fn a_pane_of_the_view_decides() {
        let view = json!({"pane_id":"t2","panes":[
            {"id":"t1","provider":"claude-code"},
            {"id":"t2","provider":"antigravity"},
            {"id":"t3","provider":"bogus"},
        ]});
        assert_eq!(Provider::for_view(&view), Provider::Antigravity);
        assert_eq!(Provider::of_pane(&view, &json!("t1")), Provider::ClaudeCode);
        assert_eq!(Provider::of_pane(&view, &json!("t3")), Provider::Shell);
        for view in [json!({"panes":view["panes"]}), json!({"pane_id":"t9","panes":view["panes"]}), json!({})] {
            assert_eq!(Provider::for_view(&view), Provider::Shell);
        }
    }
}
