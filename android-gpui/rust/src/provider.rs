//! Which coding agent runs in a pane, and how a message is submitted to it.
//!
//! Every send ends here: the composer and held messages (a paste, then
//! [`after_paste`]), the toolbar's Enter ([`enter`]), and `pane.send` through
//! herdr-core's `terminal.send` (its own paste and Enter, then [`after_enter`]).
//! [`Provider::detect`] reads the daemon's own `status.app` first, then the
//! `agent.kind` label, then the program (the argv after `aswap run`), because
//! agents run as `aswap run agy` (the process is `aswap`) and labels can be
//! missing or wrong.
//!
//! # Antigravity's Vim prompt
//!
//! Probed on agy 1.5.21 (Vim editor mode on), keys written raw:
//!
//! | Mode, state | Input | Result |
//! |---|---|---|
//! | Insert, idle | bracketed paste | in the prompt, still Insert (`-- INSERT --` on the status line) |
//! | Insert, idle | Enter | a newline; nothing is submitted |
//! | Insert, idle | Escape | Normal mode, prompt kept |
//! | Normal, idle | Enter | submitted |
//! | Normal, idle | bracketed paste | in the prompt, still Normal |
//! | Normal, idle | Escape | nothing; the prompt is kept |
//! | after a submit | | Normal mode, prompt empty |
//! | Insert, working | Escape | Normal mode; the turn keeps running |
//! | Normal, working | Enter | queued (`alt+m to send immediately`) |
//! | queued, working | Alt+M | sent into the running turn |
//! | Normal, working | Escape | **the turn is cancelled** |
//!
//! A long paste shows as `[Pasted text #N +L lines]` or `[Pasted text #N C chars]`.
//!
//! So the hard rule: Escape goes only after a *positive* read of the
//! `-- INSERT --` badge, on a fresh screen taken after the paste and right
//! before the Escape. Never on a guess, a timeout or a stale screen: when
//! unsure, Enter alone, whose worst case is a newline in the prompt, never a
//! cancelled turn. The phone's copy of the screen lags the program by the
//! link's latency, and right after our own Escape and Enter (the first of
//! several held messages, say) it can still show the badge while agy is
//! already in Normal mode and working. A screen counts as fresh only when its
//! prompt box shows this very paste: agy draws the paste after every key sent
//! before it. Claude Code draws the same badge for its own Vim mode, where
//! Enter submits, so only Antigravity's screen is ever read.

use crate::agent_history;
use gpui_rio::ghost::PromptKind;
use serde_json::Value;
use std::time::Duration;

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

/// How a pasted message is submitted.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum Submit {
    /// Enter submits (Claude Code, Codex, Gemini CLI, a shell).
    Enter,
    /// Enter in Vim Insert mode is a newline: leave Insert mode first, but
    /// only on a positive, fresh read of the badge (Antigravity).
    LeaveInsert,
}

/// A provider's send-now key.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum Key {
    CtrlEnter,
    AltM,
}

impl Key {
    /// The app's key name (`model::valid_key`), as the phone sends it.
    pub(crate) const fn name(self) -> &'static str {
        match self {
            Self::CtrlEnter => "ctrl+enter",
            Self::AltM => "alt+m",
        }
    }
}

/// What a provider's input needs.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) struct Input {
    pub(crate) submit: Submit,
    /// The key that sends a message queued while a turn runs at once, on the
    /// then-empty prompt. Codex needs none: its Enter already steers the turn.
    pub(crate) send_now: Option<Key>,
    /// Whose prompt shape the screen shows (the composer's ghost text).
    pub(crate) prompt: PromptKind,
    /// Whose session files hold its conversation.
    pub(crate) history: Option<agent_history::Kind>,
}

const CLAUDE_CODE: Input = Input {
    submit: Submit::Enter,
    // Claude Code 2.1.337: "Queued · ctrl+enter to send now"; Enter on the
    // empty prompt does nothing.
    send_now: Some(Key::CtrlEnter),
    prompt: PromptKind::Claude,
    history: Some(agent_history::Kind::Claude),
};
const CODEX: Input = Input {
    submit: Submit::Enter,
    send_now: None,
    prompt: PromptKind::Codex,
    history: Some(agent_history::Kind::Codex),
};
const GEMINI: Input = Input {
    submit: Submit::Enter,
    send_now: None,
    prompt: PromptKind::Gemini,
    history: None,
};
const ANTIGRAVITY: Input = Input {
    submit: Submit::LeaveInsert,
    send_now: Some(Key::AltM),
    // agy draws Claude's prompt box: a full-width rule above and below a `>` line.
    prompt: PromptKind::Claude,
    history: None,
};
const SHELL: Input = Input {
    submit: Submit::Enter,
    send_now: None,
    prompt: PromptKind::Other,
    history: None,
};

impl Provider {
    /// For a herdr-core terminal (`terminal.list`'s entries).
    pub(crate) fn detect(terminal: &Value) -> Self {
        fn text(value: &Value) -> Option<&str> {
            value.as_str().filter(|s| !s.is_empty())
        }
        text(&terminal["status"]["app"])
            .and_then(Self::named)
            .or_else(|| text(&terminal["labels"]["agent.kind"]).and_then(Self::named))
            .or_else(|| Self::running(&terminal["foreground"]["argv"]))
            .or_else(|| Self::running(&terminal["argv"]))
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
        serde_json::json!({
            "provider": self.name(),
            "send_now": input.send_now.map_or("", Key::name),
            "prompt": prompt,
            "history": input.history.map_or("", agent_history::Kind::name),
        })
    }

    /// The focused pane of `view` (the session's view: `pane_id` and its
    /// `panes`) and its status; a shell when the view does not list it.
    pub(crate) fn for_view(view: &Value) -> (Self, Status) {
        let focused = &view["pane_id"];
        view["panes"]
            .as_array()
            .and_then(|panes| panes.iter().find(|pane| !focused.is_null() && pane["id"] == *focused))
            .map_or((Self::Shell, Status::Unknown), |pane| {
                let provider = pane["provider"].as_str().and_then(Self::parse).unwrap_or(Self::Shell);
                (provider, Status::parse(pane["status"].as_str().unwrap_or("")))
            })
    }
}

/// A pane's status as its program reports it.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum Status {
    Idle,
    Working,
    Blocked,
    Done,
    Error,
    Unknown,
}

impl Status {
    pub(crate) fn parse(status: &str) -> Self {
        match status {
            "idle" => Self::Idle,
            "working" => Self::Working,
            "blocked" => Self::Blocked,
            "done" => Self::Done,
            "error" => Self::Error,
            _ => Self::Unknown,
        }
    }
}

/// One thing a send does, in order.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum Step {
    /// Escape that no reader takes for the start of a longer key.
    Escape,
    Enter,
    /// Nothing written for this long before the next step.
    Pause(Duration),
    /// Once the steps before it are written, look again: [`after_enter`].
    Check,
}

/// Between the paste and the first look at the screen.
pub(crate) const PASTE_GAP: Duration = Duration::from_millis(200);
/// The longest the paste is looked for, for a slow link.
pub(crate) const PASTE_SETTLE: Duration = Duration::from_millis(600);
/// Between looks.
const POLL: Duration = Duration::from_millis(50);
/// Between Escape and Enter. A lone ESC followed at once by CR reads as
/// Alt+Enter (a newline): agy's input reader (Bubble Tea v2) waits about
/// 50 ms after an ESC for the rest of a key.
pub(crate) const ESCAPE_GAP: Duration = Duration::from_millis(150);
/// Between a lone Enter and the look that checks it submitted.
pub(crate) const CHECK_GAP: Duration = Duration::from_millis(250);
/// The longest that look waits for a screen that settles it.
pub(crate) const CHECK_SETTLE: Duration = Duration::from_millis(1000);
/// How long after a submit the toolbar's Enter never leaves Insert mode: the
/// screen, and the pane's status, may not show that submit yet.
pub(crate) const SUBMIT_SETTLE: Duration = Duration::from_secs(3);

const LEAVE_INSERT: [Step; 3] = [Step::Escape, Step::Pause(ESCAPE_GAP), Step::Enter];

/// After `paste` was written to a pane of `input` with `status`: the steps
/// that submit it. `screen(wait)` waits `wait`, then reads the live screen.
/// Blocks for the waits: call it only where this pane's input is written, in
/// order.
pub(crate) fn after_paste(input: &Input, status: Status, paste: &str, mut screen: impl FnMut(Duration) -> String) -> Vec<Step> {
    if input.submit == Submit::Enter || status == Status::Blocked {
        return vec![Step::Enter];
    }
    let mut waited = Duration::ZERO;
    let mut wait = PASTE_GAP;
    loop {
        let text = screen(wait);
        waited += wait;
        match AgyScreen::read(&text).filter(|seen| seen.shows(paste)) {
            Some(seen) if seen.insert => return LEAVE_INSERT.to_vec(),
            // Normal mode: Enter submits.
            Some(_) => return vec![Step::Enter],
            None if waited >= PASTE_SETTLE => return vec![Step::Enter, Step::Check],
            None => wait = POLL,
        }
    }
}

/// After [`Step::Check`] (a lone Enter whose mode was never seen), or after
/// herdr-core's own paste and Enter of `paste`: Escape and Enter once more
/// when a fresh screen shows the paste still in the prompt, a newline after
/// it, in Insert mode. Otherwise nothing.
pub(crate) fn after_enter(input: &Input, status: Status, paste: &str, mut screen: impl FnMut(Duration) -> String) -> Vec<Step> {
    if input.submit == Submit::Enter || status == Status::Blocked {
        return Vec::new();
    }
    let mut waited = Duration::ZERO;
    let mut wait = CHECK_GAP;
    loop {
        let text = screen(wait);
        waited += wait;
        match AgyScreen::read(&text) {
            // The newline Enter typed in Insert mode, under this very paste.
            Some(seen) if seen.insert && seen.shows(paste) && seen.trailing_blank_rows() > trailing_newlines(paste) => {
                return LEAVE_INSERT.to_vec();
            }
            // The prompt holds something else now: the paste went.
            Some(seen) if !seen.shows(paste) => return Vec::new(),
            _ if waited >= CHECK_SETTLE => return Vec::new(),
            _ => wait = POLL,
        }
    }
}

/// The toolbar's Enter, with nothing pasted: the prompt holds what was typed
/// into it. `screen` is read now; `submitted` is how long ago this pane last
/// got a submit from the phone, if it did. Without a paste to prove the
/// screen fresh, Escape goes only where it can never cancel a turn even on a
/// stale screen: the pane reports idle or done (Escape in Normal mode then
/// does nothing) and no submit of ours is recent enough to have started a
/// turn the status does not show yet.
pub(crate) fn enter(input: &Input, status: Status, screen: &str, submitted: Option<Duration>) -> Vec<Step> {
    let settled = submitted.is_none_or(|since| since >= SUBMIT_SETTLE);
    let quiet = matches!(status, Status::Idle | Status::Done);
    if input.submit == Submit::LeaveInsert && quiet && settled && AgyScreen::read(screen).is_some_and(|seen| seen.insert) {
        return LEAVE_INSERT.to_vec();
    }
    vec![Step::Enter]
}

/// Antigravity's screen: its prompt box, between full-width rules with a
/// `>` at column 0, and whether its status line, below the last rule, starts
/// with the Insert badge.
struct AgyScreen<'a> {
    /// The box's rows, the `>` cut from the first.
    prompt: Vec<&'a str>,
    insert: bool,
}

const INSERT_BADGE: &str = "-- INSERT --";
/// The shortest row of `─` that counts as a rule (a narrow phone pane).
const MIN_RULE: usize = 8;

impl<'a> AgyScreen<'a> {
    fn read(screen: &'a str) -> Option<Self> {
        let rows: Vec<&str> = screen.lines().collect();
        let rule = |row: &str| {
            let row = row.trim();
            row.chars().count() >= MIN_RULE && row.chars().all(|c| c == '─')
        };
        // The last `>` row right under a rule; the conversation above echoes
        // earlier prompts the same way, so the last one is the live box.
        let top = (1..rows.len()).rev().find(|&i| rows[i].starts_with('>') && rule(rows[i - 1]))?;
        let bottom = top + rows[top..].iter().position(|row| rule(row))?;
        let last_rule = rows.iter().rposition(|row| rule(row))?;
        let insert = rows[last_rule + 1..].iter().any(|row| row.trim_start().starts_with(INSERT_BADGE));
        let mut prompt = rows[top..bottom].to_vec();
        prompt[0] = &prompt[0][1..];
        Some(Self { prompt, insert })
    }

    /// Whether the box holds exactly `paste`, as agy wraps and indents it
    /// (whitespace aside), or its collapsed form, `[Pasted text #N +L lines]`
    /// or `[Pasted text #N C chars]`, counting this paste.
    fn shows(&self, paste: &str) -> bool {
        let solid = |text: &str| text.chars().filter(|c| !c.is_whitespace()).collect::<String>();
        let shown = solid(&self.prompt.concat());
        let pasted = solid(paste);
        if shown.is_empty() || pasted.is_empty() {
            return false;
        }
        if shown == pasted {
            return true;
        }
        let spaced = self.prompt.join(" ").split_whitespace().collect::<Vec<_>>().join(" ");
        let Some((_, count)) = spaced
            .strip_prefix("[Pasted text #")
            .and_then(|rest| rest.strip_suffix(']'))
            .and_then(|rest| rest.split_once(' '))
        else {
            return false;
        };
        if let Some(lines) = count.strip_prefix('+').and_then(|c| c.strip_suffix(" lines")) {
            lines.parse() == Ok(paste.lines().count())
        } else if let Some(chars) = count.strip_suffix(" chars") {
            chars.parse() == Ok(paste.chars().count()) || chars.parse() == Ok(paste.len())
        } else {
            false
        }
    }

    fn trailing_blank_rows(&self) -> usize {
        self.prompt.iter().rev().take_while(|row| row.trim().is_empty()).count()
    }
}

fn trailing_newlines(text: &str) -> usize {
    text.chars().rev().take_while(|&c| c == '\n').count()
}

#[cfg(test)]
mod tests {
    #![allow(clippy::unwrap_used)]
    use super::*;
    use serde_json::json;

    const RULE: &str = "────────────────────────────────────────";

    /// An agy screen: the conversation, the prompt box holding `prompt`'s
    /// rows, and the status line (and any rows under it).
    fn agy(prompt: &[&str], status: &[&str]) -> String {
        let mut rows = vec!["● Done.".to_owned(), String::new(), RULE.to_owned()];
        for (i, row) in prompt.iter().enumerate() {
            rows.push(if i == 0 { format!("> {row}") } else { format!("  {row}") });
        }
        rows.push(RULE.to_owned());
        rows.extend(status.iter().map(|row| (*row).to_owned()));
        rows.join("\n")
    }

    const INSERT: &str = "-- INSERT -- ? for shortcuts        auto · Gemini 4 Neon · low";
    const INSERT_WORKING: &str = "-- INSERT -- esc to cancel        auto · Gemini 4 Neon · low";
    const NORMAL: &str = "? for shortcuts        auto · Gemini 4 Neon · low";
    const NORMAL_WORKING: &str = "esc to cancel        auto · Gemini 4 Neon · low";

    fn agent(labels: Value, app: &str, argv: Value) -> Value {
        json!({"labels": labels, "status": {"app": app, "state": "idle"}, "foreground": {"argv": argv}})
    }

    #[test]
    fn the_daemon_then_the_label_then_the_program_names_the_provider() {
        use Provider::*;
        let rows = [
            // status.app first: the deacon labelled claude that is agy.
            (agent(json!({"agent.kind":"claude"}), "antigravity", json!(["aswap", "run", "agy"])), Antigravity),
            (agent(json!({}), "claude-code", json!([])), ClaudeCode),
            (agent(json!({}), "codex", json!([])), Codex),
            (agent(json!({}), "gemini", json!([])), Gemini),
            // An unknown app does not hide the label.
            (agent(json!({"agent.kind":"codex"}), "vim", json!([])), Codex),
            // No app reported: the label.
            (agent(json!({"agent.kind":"agy"}), "", json!([])), Antigravity),
            (agent(json!({"agent.kind":"Claude"}), "", json!([])), ClaudeCode),
            // Neither: the program after `aswap run`, or the program itself.
            (agent(json!({}), "", json!(["/nix/store/x-aswap/bin/aswap", "run", "agy"])), Antigravity),
            (agent(json!({}), "", json!(["aswap", "run", "codex", "--auto"])), Codex),
            (agent(json!({}), "", json!(["/usr/bin/claude", "--model", "opus"])), ClaudeCode),
            (agent(json!({}), "", json!(["aswap", "login"])), Shell),
            (agent(json!({}), "", json!(["zsh"])), Shell),
            (json!({"argv": ["agy"]}), Antigravity),
            (json!({}), Shell),
        ];
        for (terminal, provider) in rows {
            assert_eq!(Provider::detect(&terminal), provider, "{terminal}");
            assert_eq!(Provider::parse(provider.name()), Some(provider));
        }
        assert_eq!(Provider::parse("claude"), None, "only the view's own names parse");
    }

    #[test]
    fn each_provider_has_its_input() {
        let table = [
            (Provider::ClaudeCode, Submit::Enter, Some(Key::CtrlEnter), PromptKind::Claude, Some(agent_history::Kind::Claude)),
            (Provider::Codex, Submit::Enter, None, PromptKind::Codex, Some(agent_history::Kind::Codex)),
            (Provider::Gemini, Submit::Enter, None, PromptKind::Gemini, None),
            (Provider::Antigravity, Submit::LeaveInsert, Some(Key::AltM), PromptKind::Claude, None),
            (Provider::Shell, Submit::Enter, None, PromptKind::Other, None),
        ];
        for (provider, submit, send_now, prompt, history) in table {
            assert_eq!(*provider.input(), Input { submit, send_now, prompt, history }, "{provider:?}");
        }
        assert_eq!(
            Provider::Antigravity.view_fields(),
            json!({"provider":"antigravity","send_now":"alt+m","prompt":"claude","history":""})
        );
        assert_eq!(
            Provider::ClaudeCode.view_fields(),
            json!({"provider":"claude-code","send_now":"ctrl+enter","prompt":"claude","history":"claude"})
        );
        assert_eq!(Provider::Shell.view_fields(), json!({"provider":"shell","send_now":"","prompt":"other","history":""}));
    }

    #[test]
    fn the_focused_pane_of_the_view_decides() {
        let view = json!({"pane_id":"t2","panes":[
            {"id":"t1","provider":"claude-code","status":"idle"},
            {"id":"t2","provider":"antigravity","status":"working"},
        ]});
        assert_eq!(Provider::for_view(&view), (Provider::Antigravity, Status::Working));
        let claude = json!({"pane_id":"t1","panes":view["panes"]});
        assert_eq!(Provider::for_view(&claude), (Provider::ClaudeCode, Status::Idle));
        for view in [json!({"panes":view["panes"]}), json!({"pane_id":"t9","panes":view["panes"]}), json!({})] {
            assert_eq!(Provider::for_view(&view), (Provider::Shell, Status::Unknown));
        }
    }

    /// One send against a fake screen: the screens shown at each look, in
    /// order (the last repeats), and what each look waited.
    struct Fake {
        screens: Vec<String>,
        looks: usize,
        waited: Vec<Duration>,
    }

    impl Fake {
        fn new(screens: &[String]) -> Self {
            Self { screens: screens.to_vec(), looks: 0, waited: Vec::new() }
        }
        fn look(&mut self, wait: Duration) -> String {
            self.waited.push(wait);
            let screen = self.screens[self.looks.min(self.screens.len() - 1)].clone();
            self.looks += 1;
            screen
        }
        /// A paste then its submit, as the runners do: [`after_paste`], and
        /// [`after_enter`] in place of its [`Step::Check`].
        fn send(&mut self, provider: Provider, status: Status, paste: &str) -> Vec<Step> {
            let input = provider.input();
            let mut steps = after_paste(input, status, paste, |wait| self.look(wait));
            if steps.last() == Some(&Step::Check) {
                steps.pop();
                steps.extend(after_enter(input, status, paste, |wait| self.look(wait)));
            }
            steps
        }
    }

    const ENTER: [Step; 1] = [Step::Enter];
    /// The looks after a paste before [`PASTE_SETTLE`] gives up: at 200 ms, then every 50 ms to 600.
    const UNSURE_LOOKS: usize = 9;

    #[test]
    fn a_paste_is_submitted_as_its_provider_and_a_fresh_screen_say() {
        use Provider::*;
        use Status::*;
        let paste = "fix the tests";
        let empty = agy(&[""], &[NORMAL]);
        let stale_insert = agy(&["an earlier message"], &[INSERT]);
        let pasted_insert = agy(&[paste], &[INSERT]);
        let pasted_insert_working = agy(&[paste], &[INSERT_WORKING]);
        let pasted_normal = agy(&[paste], &[NORMAL]);
        let pasted_normal_working = agy(&[paste], &[NORMAL_WORKING]);
        let newline_insert = agy(&[paste, ""], &[INSERT]);
        // With a task row and a rule of its own between the box and the status line.
        let tasks_insert = agy(&[paste], &["  ● [20:49:27] sleep 90 running", RULE, INSERT_WORKING]);
        // Why, the pane, the screens at each look, the steps sent.
        type Row = (&'static str, Provider, Status, Vec<String>, Vec<Step>);
        let rows: Vec<Row> = vec![
            ("claude never has its screen read, badge or not", ClaudeCode, Idle, vec![pasted_insert.clone()], ENTER.to_vec()),
            ("codex", Codex, Working, vec![pasted_insert.clone()], ENTER.to_vec()),
            ("gemini", Gemini, Idle, vec![pasted_insert.clone()], ENTER.to_vec()),
            ("a shell", Shell, Unknown, vec![pasted_insert.clone()], ENTER.to_vec()),
            ("agy, Insert after the paste", Antigravity, Idle, vec![pasted_insert.clone()], LEAVE_INSERT.to_vec()),
            ("agy, Insert while working: Escape only leaves Insert", Antigravity, Working, vec![pasted_insert_working], LEAVE_INSERT.to_vec()),
            ("agy, Insert under a task row", Antigravity, Working, vec![tasks_insert], LEAVE_INSERT.to_vec()),
            ("agy, Normal: Enter submits", Antigravity, Idle, vec![pasted_normal.clone()], ENTER.to_vec()),
            ("agy, Normal while working never gets Escape", Antigravity, Working, vec![pasted_normal_working.clone()], ENTER.to_vec()),
            ("agy, the paste shows late, in Insert", Antigravity, Idle, vec![empty.clone(), empty.clone(), pasted_insert.clone()], LEAVE_INSERT.to_vec()),
            (
                "agy, a stale screen's badge without the paste: Enter, then the check finds it gone",
                Antigravity,
                Working,
                [vec![stale_insert; 3], vec![empty.clone(); 7]].concat(),
                ENTER.to_vec(),
            ),
            (
                "agy, badge missing at 600 ms: Enter only, and the check sees it submitted",
                Antigravity,
                Idle,
                vec![empty.clone(); 10],
                ENTER.to_vec(),
            ),
            (
                "agy, the paste shows only after the lone Enter, a newline in Insert: Escape and Enter once more",
                Antigravity,
                Idle,
                [vec![empty.clone(); UNSURE_LOOKS], vec![pasted_insert.clone(), newline_insert]].concat(),
                [ENTER.as_slice(), &LEAVE_INSERT].concat(),
            ),
            (
                "agy, the check never settles: nothing more",
                Antigravity,
                Idle,
                [vec![empty.clone(); UNSURE_LOOKS], vec![pasted_insert.clone()]].concat(),
                ENTER.to_vec(),
            ),
            ("agy blocked on its own question: Enter as ever, no look", Antigravity, Blocked, vec![pasted_insert.clone()], ENTER.to_vec()),
        ];
        for (why, provider, status, screens, expected) in rows {
            let mut fake = Fake::new(&screens);
            assert_eq!(fake.send(provider, status, paste), expected, "{why}");
            if provider.input().submit == Submit::Enter || status == Blocked {
                assert_eq!(fake.looks, 0, "{why}: never read");
            } else {
                assert_eq!(fake.waited[0], PASTE_GAP, "{why}: the first look after the paste had its effect");
                let looked: Duration = fake.waited.iter().sum();
                assert!(looked <= PASTE_SETTLE + CHECK_SETTLE + POLL * 2, "{why}: bounded, {looked:?}");
            }
        }
    }

    #[test]
    fn the_badge_must_be_on_the_status_line_and_the_paste_in_the_box() {
        let paste = "one\ntwo";
        let looks = [
            (agy(&["one", "two"], &[INSERT]), Some(true)),
            // Indented badge (as Claude draws it) still reads.
            (agy(&["one", "two"], &["  -- INSERT --"]), Some(true)),
            (agy(&["one two"], &[INSERT]), Some(true)),
            // A timer row under the status line.
            (agy(&["one", "two"], &[INSERT, "  ● [23:25:28] 10m timer running"]), Some(true)),
            (agy(&["one", "two"], &[NORMAL]), Some(false)),
            (agy(&["one", "two"], &["-- VISUAL --"]), Some(false)),
            // The badge quoted in the box is not the status line.
            (agy(&["one", "-- INSERT --"], &[NORMAL]), None),
            // A draft before the paste: not this paste alone.
            (agy(&["draft one", "two"], &[INSERT]), None),
            (agy(&[""], &[INSERT]), None),
            // Collapsed forms that count this paste, and ones that do not.
            (agy(&["[Pasted text #3 +2 lines]"], &[INSERT]), Some(true)),
            (agy(&["[Pasted text #3 +30 lines]"], &[INSERT]), None),
            (agy(&["[Pasted text #1 7 chars]"], &[INSERT]), Some(true)),
            (agy(&["[Pasted text #1 1889 chars]"], &[INSERT]), None),
            // No box at all (vim, a pager, a shell): never read as agy's.
            (["file.txt", "-- INSERT --"].join("\n"), None),
            (String::new(), None),
        ];
        for (screen, insert) in looks {
            let seen = AgyScreen::read(&screen).filter(|seen| seen.shows(paste));
            assert_eq!(seen.map(|seen| seen.insert), insert, "{screen}");
        }
        // The live box is the last one; the conversation echoes older prompts the same way.
        let echoed = [RULE, "> one two", "⣯  Generating...", RULE, "> ", RULE, INSERT].join("\n");
        assert!(!AgyScreen::read(&echoed).unwrap().shows(paste));
    }

    /// herdr-core's `terminal.send` (`pane.send`) types the paste and Enter
    /// itself; only the check runs after it.
    #[test]
    fn after_a_core_send_only_a_newline_left_in_insert_mode_gets_escape_and_enter() {
        let paste = "status report please";
        let check = |provider: Provider, status: Status, screens: Vec<String>| {
            let mut fake = Fake::new(&screens);
            after_enter(provider.input(), status, paste, |wait| fake.look(wait))
        };
        let newline = agy(&[paste, ""], &[INSERT]);
        let submitted = agy(&[""], &[NORMAL_WORKING]);
        assert_eq!(check(Provider::Antigravity, Status::Idle, vec![newline.clone()]), LEAVE_INSERT);
        assert_eq!(check(Provider::Antigravity, Status::Idle, vec![submitted]), []);
        // The paste before its Enter showed (no newline yet): wait for the screen to catch up.
        assert_eq!(check(Provider::Antigravity, Status::Idle, vec![agy(&[paste], &[INSERT]), newline.clone()]), LEAVE_INSERT);
        // Still in the box but in Normal mode: never Escape.
        assert_eq!(check(Provider::Antigravity, Status::Working, vec![agy(&[paste, ""], &[NORMAL_WORKING])]), []);
        // A paste that ends in a line break needs one blank row more.
        let mut fake = Fake::new(&[agy(&["a", ""], &[INSERT])]);
        assert_eq!(after_enter(Provider::Antigravity.input(), Status::Idle, "a\n", |w| fake.look(w)), []);
        let mut fake = Fake::new(&[agy(&["a", "", ""], &[INSERT])]);
        assert_eq!(after_enter(Provider::Antigravity.input(), Status::Idle, "a\n", |w| fake.look(w)), LEAVE_INSERT);
        assert_eq!(check(Provider::ClaudeCode, Status::Idle, vec![newline.clone()]), []);
        assert_eq!(check(Provider::Antigravity, Status::Blocked, vec![newline]), []);
    }

    #[test]
    fn the_toolbar_enter_leaves_insert_mode_only_where_escape_cannot_cancel() {
        use Status::*;
        let typed = agy(&["typed by hand"], &[INSERT]);
        let long_ago = Some(SUBMIT_SETTLE);
        let rows = [
            ("idle, Insert", Provider::Antigravity, Idle, typed.clone(), None, LEAVE_INSERT.to_vec()),
            ("done, Insert, last submit long ago", Provider::Antigravity, Done, typed.clone(), long_ago, LEAVE_INSERT.to_vec()),
            ("working: the screen may be stale, Escape could cancel", Provider::Antigravity, Working, typed.clone(), None, ENTER.to_vec()),
            ("a submit just now: its turn may not show yet", Provider::Antigravity, Idle, typed.clone(), Some(Duration::from_millis(500)), ENTER.to_vec()),
            ("blocked", Provider::Antigravity, Blocked, typed.clone(), None, ENTER.to_vec()),
            ("unknown status", Provider::Antigravity, Unknown, typed.clone(), None, ENTER.to_vec()),
            ("Normal", Provider::Antigravity, Idle, agy(&["typed"], &[NORMAL]), None, ENTER.to_vec()),
            ("claude's own Vim badge", Provider::ClaudeCode, Idle, typed, None, ENTER.to_vec()),
        ];
        for (why, provider, status, screen, submitted, expected) in rows {
            assert_eq!(enter(provider.input(), status, &screen, submitted), expected, "{why}");
        }
    }
}
