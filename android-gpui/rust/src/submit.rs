//! How a composer message, once pasted, is submitted in the pane it went to.
//!
//! Enter submits in Claude Code, Codex, a shell, and Antigravity (`agy`)
//! without Vim mode. With Antigravity's Vim mode on (`/settings` › Editor
//! Mode), Enter in Insert mode inserts a newline unless the user also turned
//! on Insert First; in Normal mode Enter submits (agy 1.5.13's own changelog).
//! So in Insert mode the message is left in Insert mode with Escape and then
//! submitted with Enter. Escape is sent nowhere else: Claude Code and
//! Antigravity outside Insert mode read it as "interrupt" ("esc to cancel").

use serde_json::Value;
use std::time::Duration;

/// How a pasted message is submitted.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum Submit {
    /// Enter, as before: every program but Antigravity in Vim Insert mode.
    Enter,
    /// Escape (to Vim Normal mode), [`ESCAPE_GAP`], then Enter: Antigravity
    /// showing its `-- INSERT --` badge.
    LeaveInsertThenEnter,
}

/// Between Escape and Enter. A lone ESC followed at once by CR reads as
/// Alt+Enter (a newline): Antigravity's input reader (Bubble Tea v2) waits
/// about 50 ms after an ESC for the rest of a key. Under the kitty keyboard
/// protocol Escape is unambiguous and the gap only costs this much latency.
pub(crate) const ESCAPE_GAP: Duration = Duration::from_millis(150);

/// Antigravity's Vim Insert badge, in its status line under the prompt.
const INSERT_BADGE: &str = "-- INSERT --";

/// How many of the screen's last non-blank rows can hold the status line.
const STATUS_ROWS: usize = 2;

impl Submit {
    /// For the focused pane of `view` (the session's view: `pane_id` and its
    /// `panes`), whose live screen is `screen`.
    pub(crate) fn for_view(view: &Value, screen: &str) -> Self {
        let focused = &view["pane_id"];
        let pane = view["panes"]
            .as_array()
            .and_then(|panes| panes.iter().find(|pane| !focused.is_null() && pane["id"] == *focused));
        let Some(pane) = pane else {
            return Self::Enter;
        };
        let field = |key: &str| pane[key].as_str().unwrap_or("");
        Self::choose(field("kind"), field("program"), screen)
    }

    /// For a pane whose agent hook named `kind` ("agy", "claude", ...),
    /// whose foreground program is `program`, and whose live screen is `screen`.
    pub(crate) fn choose(kind: &str, program: &str, screen: &str) -> Self {
        let antigravity = matches!(kind, "agy" | "antigravity") || program == "agy";
        if antigravity && in_insert_mode(screen) {
            Self::LeaveInsertThenEnter
        } else {
            Self::Enter
        }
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
    use super::Submit;
    use serde_json::json;

    const RULE: &str = "────────────────────────────────────────";

    fn agy_screen(status: &str) -> String {
        ["● Done.", "", RULE, ">", RULE, status].join("\n")
    }

    #[test]
    fn antigravity_in_vim_insert_mode_leaves_insert_mode_first() {
        let screen = agy_screen("-- INSERT --  ? for shortcuts        auto · Gemini · low");
        assert_eq!(Submit::choose("agy", "agy", &screen), Submit::LeaveInsertThenEnter);
        assert_eq!(Submit::choose("antigravity", "", &screen), Submit::LeaveInsertThenEnter);
        // Unlabelled, but its own program in the foreground.
        assert_eq!(Submit::choose("", "agy", &screen), Submit::LeaveInsertThenEnter);
        // A timer row under the status line still leaves the badge in reach.
        let with_timer = format!("{screen}\n  ● [23:25:28] 10m timer running");
        assert_eq!(Submit::choose("agy", "", &with_timer), Submit::LeaveInsertThenEnter);
    }

    #[test]
    fn antigravity_without_the_insert_badge_gets_enter_alone() {
        // Vim mode off, or in Normal mode: Enter submits, and Escape would
        // cancel a running turn ("esc to cancel").
        for status in [
            "? for shortcuts        auto · Gemini 4 Neon · low",
            "esc to cancel     auto · model · high",
            "-- VISUAL --",
        ] {
            assert_eq!(Submit::choose("agy", "agy", &agy_screen(status)), Submit::Enter, "{status}");
        }
        // The badge quoted in the conversation, well above the status line.
        let quoted = ["vim shows -- INSERT -- here", RULE, ">", RULE, "? for shortcuts"].join("\n");
        assert_eq!(Submit::choose("agy", "agy", &quoted), Submit::Enter);
        assert_eq!(Submit::choose("agy", "agy", ""), Submit::Enter);
    }

    #[test]
    fn every_other_program_gets_enter_whatever_its_screen_shows() {
        let insert = agy_screen("-- INSERT --");
        for (kind, program) in [
            ("claude", "claude"),
            ("codex", "codex"),
            ("gemini", "gemini"),
            ("", "zsh"),
            // vim itself shows the same badge on its last row.
            ("", "vim"),
            ("", ""),
        ] {
            assert_eq!(Submit::choose(kind, program, &insert), Submit::Enter, "{kind} {program}");
        }
    }

    #[test]
    fn the_focused_pane_of_the_view_decides() {
        let insert = agy_screen("-- INSERT --");
        let view = json!({"pane_id":"t2","panes":[
            {"id":"t1","kind":"claude","program":"claude"},
            {"id":"t2","kind":"agy","program":"agy"},
        ]});
        assert_eq!(Submit::for_view(&view, &insert), Submit::LeaveInsertThenEnter);
        let claude = json!({"pane_id":"t1","panes":view["panes"]});
        assert_eq!(Submit::for_view(&claude, &insert), Submit::Enter);
        // No focused pane, or one the view does not list: Enter.
        assert_eq!(Submit::for_view(&json!({"panes":view["panes"]}), &insert), Submit::Enter);
        assert_eq!(Submit::for_view(&json!({"pane_id":"t9","panes":view["panes"]}), &insert), Submit::Enter);
        assert_eq!(Submit::for_view(&json!({}), &insert), Submit::Enter);
    }
}
