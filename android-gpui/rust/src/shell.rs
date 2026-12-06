//! Raw SSH shells: the host's own login shell on a remote PTY, parsed and drawn
//! by the vendored Rio terminal instead of Herdr's protocol. Herdr's panes,
//! rail and agent status do not exist in this mode; the host's shell does.
use crate::{
    model::{self, Command, Palette},
    remote::{self, Error, Result},
    submit::Submit,
};
use gpui_rio::{KeyPress, Session, TerminalColor, TerminalTheme, Then};
use herdr_remote_transport::{BridgeGuard, CancellationToken, ShellExit};
use std::{
    collections::HashMap,
    sync::{
        Arc, LazyLock, Mutex, MutexGuard, PoisonError,
        atomic::{AtomicU64, Ordering},
    },
    time::Duration,
};

/// Each shell holds an SSH connection, a runtime and a scrollback grid.
const MAX_SHELLS: usize = 4;
/// What remote programs are told they draw on; Rio implements xterm's set.
const TERM: &str = "xterm-256color";
/// How long the reader idles before flushing an unfinished synchronized update.
const READ_TIMEOUT: Duration = Duration::from_millis(50);

struct Shell {
    session: Arc<Session>,
    /// Set when the host ended the shell, not when the connection was lost.
    exit: ShellExit,
    guard: BridgeGuard,
    runtime: tokio::runtime::Runtime,
}

static SHELLS: LazyLock<Mutex<HashMap<u64, Shell>>> = LazyLock::new(Default::default);
static NEXT_ID: AtomicU64 = AtomicU64::new(1);

fn shells() -> MutexGuard<'static, HashMap<u64, Shell>> {
    SHELLS.lock().unwrap_or_else(PoisonError::into_inner)
}

/// The palette as a terminal theme, so colour queries match what is drawn.
pub(crate) fn theme(palette: &Palette) -> TerminalTheme {
    let color = |rgb: u32| TerminalColor {
        r: (rgb >> 16) as u8,
        g: (rgb >> 8) as u8,
        b: rgb as u8,
    };
    TerminalTheme::new(
        color(palette.background),
        color(palette.foreground),
        palette.ansi.map(color),
    )
}

/// Connects, starts a login shell on a `columns` × `rows` PTY and returns its
/// handle. Blocks for the SSH handshake, so call it from a worker thread.
pub fn open(config: &str, credentials: &str, columns: u16, rows: u16) -> Result<u64> {
    if shells().len() >= MAX_SHELLS {
        return Err(Error::Capacity);
    }
    let (config, _) = remote::parse_config(config)?;
    let credentials = remote::parse_credentials(credentials)?;
    let runtime = tokio::runtime::Builder::new_multi_thread()
        .worker_threads(1)
        .enable_all()
        .build()?;
    let ssh = runtime.block_on(herdr_remote_transport::connect(
        &config,
        credentials,
        CancellationToken::new(),
    ))?;
    let shell = runtime.block_on(ssh.into_shell(TERM, u32::from(columns), u32::from(rows)))?;
    let exit = shell.exit();
    let (socket, size, guard) = shell.into_parts();
    let started = (|| -> Result<Arc<Session>> {
        socket.set_read_timeout(Some(READ_TIMEOUT))?;
        let output = socket.try_clone()?;
        Ok(Session::start(
            output,
            socket,
            move |columns, rows| size.resize(u32::from(columns), u32::from(rows)),
            theme(&model::palette()),
            columns,
            rows,
        )?)
    })();
    let session = match started {
        Ok(session) => session,
        Err(error) => {
            runtime.block_on(guard.shutdown());
            return Err(error);
        }
    };
    let mut all = shells();
    if all.len() >= MAX_SHELLS {
        drop(all);
        runtime.block_on(guard.shutdown());
        return Err(Error::Capacity);
    }
    let id = NEXT_ID.fetch_add(1, Ordering::Relaxed);
    all.insert(
        id,
        Shell {
            session,
            exit,
            guard,
            runtime,
        },
    );
    Ok(id)
}

pub fn session(id: u64) -> Option<Arc<Session>> {
    shells().get(&id).map(|shell| shell.session.clone())
}

/// Sends one mailbox command (the JSON `nativeTakeCommand` returns). False when
/// the shell's input queue is full and the command was not sent.
pub fn input(id: u64, raw: &str) -> Result<bool> {
    let command = model::parse_command(raw)?;
    let session = session(id).ok_or(Error::Closed)?;
    Ok(send(&session, &command))
}

/// Whether the remote shell is still running.
pub fn alive(id: u64) -> bool {
    session(id).is_some_and(|session| session.is_alive())
}

/// Whether the host ended the shell (it exited) rather than its connection
/// being lost: once `alive` is false, the phone says "exited" for the one and
/// offers a new shell for the other. Never replays anything either way.
pub fn exited(id: u64) -> bool {
    shells().get(&id).is_some_and(|shell| shell.exit.exited())
}

/// The rows on screen, for copying.
pub fn text(id: u64) -> Option<String> {
    session(id).map(|session| session.screen_text())
}

/// Forgets the shell and ends its SSH connection on a background thread, so
/// any thread may call this, including Android's UI thread.
pub fn close(id: u64) -> bool {
    let Some(Shell { guard, runtime, .. }) = shells().remove(&id) else {
        return false;
    };
    // If no thread can start, the guard's drop still cancels the connection.
    let _ = std::thread::Builder::new()
        .name("herdr-shell-close".into())
        .spawn(move || {
            runtime.block_on(guard.shutdown());
            drop(runtime);
        });
    true
}

pub(crate) fn send(session: &Session, command: &Command) -> bool {
    match command {
        Command::Text { text } => session.type_text(text),
        Command::Keys { keys } => keys.iter().all(|key| send_key(session, key)),
        Command::Submit { text } => session.type_text(text) && send_key(session, "enter"),
        Command::Compose { text } => compose(session, text, Submit::Enter),
        Command::Close => false,
    }
}

/// A composer message: one paste, then submitted as `submit` says. For
/// Antigravity the decision runs on the input thread behind the paste, with
/// the screen as the paste left it; Escape, the pause and Enter go in order,
/// so no other input lands between them.
pub(crate) fn compose(session: &Session, text: &str, submit: Submit) -> bool {
    if !session.paste(text) {
        return false;
    }
    let enter = match submit {
        Submit::Enter => return send_key(session, "enter"),
        Submit::AfterPaste => session.key_bytes(&KeyPress {
            key: "enter".into(),
            control: false,
            alt: false,
            shift: false,
            text: None,
        }),
    };
    let Some(enter) = enter else {
        return false;
    };
    session.then(move |live| {
        if crate::submit::leaves_insert_after_paste(|| live.text()) {
            vec![
                Then::Write(live.escape_bytes()),
                Then::Pause(crate::submit::ESCAPE_GAP),
                Then::Write(enter),
            ]
        } else {
            vec![Then::Write(enter)]
        }
    })
}

/// One of the app's key names (see `model::valid_key`) as a terminal key.
/// Single characters that are not terminal keys (space, digits, y/n) are typed.
fn send_key(session: &Session, name: &str) -> bool {
    let (modifier, key) = name.split_once('+').unwrap_or(("", name));
    let key = if key == "esc" { "escape" } else { key };
    let typed = if key == "space" { " " } else { key };
    let press = KeyPress {
        key: key.into(),
        control: modifier == "ctrl",
        alt: modifier == "alt",
        shift: modifier == "shift",
        text: (typed.chars().count() == 1).then(|| typed.into()),
    };
    if session.key(&press) {
        return true;
    }
    match &press.text {
        Some(text) if modifier.is_empty() => session.type_text(text),
        _ => false,
    }
}

#[cfg(test)]
mod tests {
    #![allow(clippy::unwrap_used)]
    use super::{Command, close, compose, input, send, theme};
    use crate::submit::{ESCAPE_GAP, PASTE_GAP, Submit};
    use std::time::Instant;
    use crate::{model, remote::Error};
    use gpui_rio::Session;
    use std::{io::Read, os::unix::net::UnixStream, time::Duration};

    #[test]
    fn commands_become_the_bytes_a_shell_expects() {
        let (local, mut remote) = UnixStream::pair().unwrap();
        local
            .set_read_timeout(Some(Duration::from_millis(20)))
            .unwrap();
        remote
            .set_read_timeout(Some(Duration::from_secs(2)))
            .unwrap();
        let session = Session::start(
            local.try_clone().unwrap(),
            local,
            |_, _| {},
            theme(&model::palette()),
            80,
            24,
        )
        .unwrap();
        let keys = [
            "ctrl+c",
            "esc",
            "alt+x",
            "space",
            "y",
            "7",
            "shift+tab",
            "up",
            "f5",
            "backspace",
        ];
        assert!(send(
            &session,
            &Command::Keys {
                keys: keys.map(String::from).to_vec()
            }
        ));
        assert!(send(&session, &Command::Submit { text: "ls".into() }));
        assert!(send(&session, &Command::Text { text: "é".into() }));
        // Not bracketed: the shell never enabled bracketed paste. Escapes are
        // dropped and line breaks become carriage returns before the Enter.
        assert!(send(
            &session,
            &Command::Compose {
                text: "a\nb\x1b".into()
            }
        ));
        let expected = "\x03\x1b\x1bx y7\x1b[Z\x1b[A\x1b[15~\x7fls\réa\rb\r".as_bytes();
        let mut received = vec![0; expected.len()];
        remote.read_exact(&mut received).unwrap();
        assert_eq!(received, expected);
    }

    /// A live-only composer message to an idle Antigravity: the screen as
    /// the paste left it decides. Normal mode before, Insert after (the paste
    /// switched modes): Escape, then Enter as a write of its own after the
    /// gap, so the program never reads ESC CR (Alt+Enter, a newline). Still
    /// Normal after it: Enter alone. Input typed meanwhile waits its turn.
    /// Raw keys are as before, Escape and Enter included, and so is a plain
    /// compose.
    #[test]
    fn a_compose_to_antigravity_decides_after_the_paste() {
        use std::io::Write;
        let (local, mut remote) = UnixStream::pair().unwrap();
        local
            .set_read_timeout(Some(Duration::from_millis(20)))
            .unwrap();
        remote
            .set_read_timeout(Some(Duration::from_secs(3)))
            .unwrap();
        let session = Session::start(
            local.try_clone().unwrap(),
            local,
            |_, _| {},
            theme(&model::palette()),
            80,
            24,
        )
        .unwrap();
        let mut draw = remote.try_clone().unwrap();
        let mut read = |expected: &[u8]| {
            let mut received = vec![0; expected.len()];
            remote.read_exact(&mut received).unwrap();
            assert_eq!(received, expected);
            Instant::now()
        };
        let normal = b"\x1b[H\x1b[2J> \r\n? for shortcuts";
        let insert = b"\x1b[H\x1b[2J> one\r\n-- INSERT --  ? for shortcuts";
        draw.write_all(normal).unwrap();
        assert!(compose(&session, "one\ntwo", Submit::AfterPaste));
        assert!(send(&session, &Command::Text { text: "z".into() }));
        let pasted = read(b"one\rtwo");
        draw.write_all(insert).unwrap();
        let escaped = read(b"\x1b");
        assert!(escaped.duration_since(pasted) >= PASTE_GAP);
        // Enter waits the whole gap behind Escape; the typed z after it.
        assert!(read(b"\r").duration_since(escaped) >= ESCAPE_GAP);
        read(b"z");
        // Normal mode stays: Enter alone.
        draw.write_all(normal).unwrap();
        assert!(compose(&session, "a", Submit::AfterPaste));
        read(b"a\r");
        assert!(compose(&session, "a\nb", Submit::Enter));
        read(b"a\rb\r");
        assert!(send(
            &session,
            &Command::Keys {
                keys: ["esc", "enter"].map(String::from).to_vec()
            }
        ));
        read(b"\x1b\r");
    }

    #[test]
    fn unknown_shells_fail_closed() {
        assert!(matches!(
            input(u64::MAX, r#"{"type":"text","text":"x"}"#),
            Err(Error::Closed)
        ));
        // Invalid commands are refused before any shell is looked up.
        assert!(matches!(
            input(u64::MAX, r#"{"type":"close"}"#),
            Err(Error::Input(_))
        ));
        assert!(!super::alive(u64::MAX));
        assert!(super::text(u64::MAX).is_none());
        assert!(!close(u64::MAX));
    }
}
