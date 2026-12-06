//! How a composer message, once pasted, is submitted in the pane it went to.
//!
//! Enter submits in Claude Code, Codex, a shell, and Antigravity (`agy`)
//! without Vim mode. With Antigravity's Vim mode on (`/settings` › Editor
//! Mode), Enter in Insert mode inserts a newline unless the user also turned
//! on Insert First; in Normal mode Enter submits (agy 1.5.13's own changelog).
//! A paste can leave it in Insert mode even when it started in Normal, so the
//! screen is read after the paste, not before: showing its `-- INSERT --`
//! badge, it gets Escape (to Normal) and then Enter. Escape is sent nowhere
//! else: Claude Code and Antigravity outside Insert mode read it as
//! "interrupt", and Antigravity while it works ("esc to cancel") too.

use serde_json::Value;
use std::time::{Duration, Instant};

/// How a pasted message is submitted.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum Submit {
    /// Enter right after the paste, as before: every program but an idle
    /// Antigravity.
    Enter,
    /// Antigravity, idle: after the paste its screen decides
    /// ([`leaves_insert_after_paste`]): Escape, [`ESCAPE_GAP`], Enter in
    /// Insert mode; else Enter.
    AfterPaste,
}

/// Between the paste and the first look at the screen: Antigravity has
/// redrawn by then (herdr-core waits as long before its Enter).
pub(crate) const PASTE_GAP: Duration = Duration::from_millis(200);

/// The longest the badge is waited for after the paste, for a slow link.
pub(crate) const PASTE_SETTLE: Duration = Duration::from_millis(600);

/// How often the screen is read again meanwhile.
const POLL: Duration = Duration::from_millis(50);

/// Between Escape and Enter. A lone ESC followed at once by CR reads as
/// Alt+Enter (a newline): Antigravity's input reader (Bubble Tea v2) waits
/// about 50 ms after an ESC for the rest of a key. Under the kitty keyboard
/// protocol Escape is unambiguous and the gap only costs this much latency.
pub(crate) const ESCAPE_GAP: Duration = Duration::from_millis(150);

/// Antigravity's Vim Insert badge, in its status line under the prompt.
const INSERT_BADGE: &str = "-- INSERT --";

/// Antigravity's hint while a turn runs: Escape would cancel it.
const RUNNING_HINT: &str = "esc to cancel";

/// How many of the screen's last non-blank rows can hold the status line.
const STATUS_ROWS: usize = 2;

impl Submit {
    /// For the focused pane of `view` (the session's view: `pane_id` and its
    /// `panes`).
    pub(crate) fn for_view(view: &Value) -> Self {
        let focused = &view["pane_id"];
        let pane = view["panes"]
            .as_array()
            .and_then(|panes| panes.iter().find(|pane| !focused.is_null() && pane["id"] == *focused));
        let Some(pane) = pane else {
            return Self::Enter;
        };
        let field = |key: &str| pane[key].as_str().unwrap_or("");
        Self::choose(field("kind"), field("program"), field("status"))
    }

    /// For a pane whose agent hook named `kind` ("agy", "claude", ...), whose
    /// foreground program is `program`, and whose reported status is `status`.
    pub(crate) fn choose(kind: &str, program: &str, status: &str) -> Self {
        let antigravity = matches!(kind, "agy" | "antigravity") || program == "agy";
        if antigravity && status != "working" {
            Self::AfterPaste
        } else {
            Self::Enter
        }
    }
}

/// After a paste into an idle Antigravity, with `screen` reading its live
/// screen: whether Escape goes before Enter. Looks after [`PASTE_GAP`], then
/// again until [`PASTE_SETTLE`] while the badge is not there. Blocks: call it
/// only on a thread that writes this pane's input, in order.
pub(crate) fn leaves_insert_after_paste(mut screen: impl FnMut() -> String) -> bool {
    let pasted = Instant::now();
    std::thread::sleep(PASTE_GAP);
    loop {
        let text = screen();
        if text.contains(RUNNING_HINT) {
            return false;
        }
        if in_insert_mode(&text) {
            return true;
        }
        if pasted.elapsed() >= PASTE_SETTLE {
            return false;
        }
        std::thread::sleep(POLL);
    }
}

/// The badge on the status line, never in the conversation or the prompt
/// above it: only the last [`STATUS_ROWS`] non-blank rows are read.
fn in_insert_mode(screen: &str) -> bool {
    screen
        .lines()
        .rev()
        .filter(|row| !row.trim().is_empty())
        .take(STATUS_ROWS)
        .any(|row| row.contains(INSERT_BADGE))
}

#[cfg(test)]
mod tests {
    use super::{PASTE_GAP, PASTE_SETTLE, Submit, in_insert_mode, leaves_insert_after_paste};
    use serde_json::json;
    use std::time::Instant;

    const RULE: &str = "────────────────────────────────────────";

    fn agy_screen(status: &str) -> String {
        ["● Done.", "", RULE, ">", RULE, status].join("\n")
    }

    #[test]
    fn idle_antigravity_decides_after_the_paste() {
        assert_eq!(Submit::choose("agy", "agy", "idle"), Submit::AfterPaste);
        assert_eq!(Submit::choose("antigravity", "", ""), Submit::AfterPaste);
        // Unlabelled, but its own program in the foreground.
        assert_eq!(Submit::choose("", "agy", "done"), Submit::AfterPaste);
        // Working: Escape would cancel the turn, so Enter as before.
        assert_eq!(Submit::choose("agy", "agy", "working"), Submit::Enter);
    }

    #[test]
    fn every_other_program_gets_enter() {
        for (kind, program) in [
            ("claude", "claude"),
            ("codex", "codex"),
            ("gemini", "gemini"),
            ("", "zsh"),
            // vim itself shows the same badge on its last row.
            ("", "vim"),
            ("", ""),
        ] {
            assert_eq!(Submit::choose(kind, program, "idle"), Submit::Enter, "{kind} {program}");
        }
    }

    #[test]
    fn the_badge_counts_only_on_the_status_line() {
        assert!(in_insert_mode(&agy_screen("-- INSERT --  ? for shortcuts        auto · Gemini · low")));
        // A timer row under the status line still leaves the badge in reach.
        assert!(in_insert_mode(&format!("{}\n  ● [23:25:28] 10m timer running", agy_screen("-- INSERT --"))));
        for status in ["? for shortcuts        auto · Gemini 4 Neon · low", "-- VISUAL --", ""] {
            assert!(!in_insert_mode(&agy_screen(status)), "{status}");
        }
        // The badge quoted in the conversation, well above the status line.
        let quoted = ["vim shows -- INSERT -- here", RULE, ">", RULE, "? for shortcuts"].join("\n");
        assert!(!in_insert_mode(&quoted));
    }

    /// The screen after the paste decides, not the one before: Normal mode
    /// before the paste, Insert after it (the paste switched modes), is Insert.
    #[test]
    fn the_screen_is_read_after_the_paste_and_until_the_badge_shows() {
        let started = Instant::now();
        let mut reads = 0;
        let insert = leaves_insert_after_paste(|| {
            reads += 1;
            agy_screen(if reads < 3 { "? for shortcuts" } else { "-- INSERT --" })
        });
        assert!(insert);
        assert!(started.elapsed() >= PASTE_GAP, "never before the paste had its effect");
        // Normal mode throughout: Enter alone, after at most the settle time.
        let started = Instant::now();
        assert!(!leaves_insert_after_paste(|| agy_screen("? for shortcuts")));
        assert!(started.elapsed() >= PASTE_SETTLE);
        // Insert mode while a turn runs: no Escape.
        assert!(!leaves_insert_after_paste(|| agy_screen("-- INSERT --  esc to cancel")));
    }

    #[test]
    fn the_focused_pane_of_the_view_decides() {
        let view = json!({"pane_id":"t2","panes":[
            {"id":"t1","kind":"claude","program":"claude","status":"idle"},
            {"id":"t2","kind":"agy","program":"agy","status":"idle"},
        ]});
        assert_eq!(Submit::for_view(&view), Submit::AfterPaste);
        let claude = json!({"pane_id":"t1","panes":view["panes"]});
        assert_eq!(Submit::for_view(&claude), Submit::Enter);
        let working = json!({"pane_id":"t2","panes":[{"id":"t2","kind":"agy","status":"working"}]});
        assert_eq!(Submit::for_view(&working), Submit::Enter);
        // No focused pane, or one the view does not list: Enter.
        assert_eq!(Submit::for_view(&json!({"panes":view["panes"]})), Submit::Enter);
        assert_eq!(Submit::for_view(&json!({"pane_id":"t9","panes":view["panes"]})), Submit::Enter);
        assert_eq!(Submit::for_view(&json!({})), Submit::Enter);
    }
}
